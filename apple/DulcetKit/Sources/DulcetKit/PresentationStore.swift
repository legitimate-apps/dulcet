import CoreGraphics
import Foundation
import Observation
#if os(iOS)
import UIKit
#endif

public enum DulcetPresentationAction: Sendable, Hashable {
    case selectDestination(DulcetSidebarDestination)
    case updateSearchQuery(String)
    case loadMoreSearchResults(DulcetSearchResultKind)
    case retrySearch
    case activateSearchResult(DulcetProviderItemID)
    case selectAlbum(DulcetProviderItemID)
    case retryAlbumTracks
    case playLibrary(shuffle: Bool)
    case playAlbum(DulcetProviderItemID, shuffle: Bool)
    case activateTrack(albumID: DulcetProviderItemID, trackID: DulcetProviderItemID)
    case downloadTrack(DulcetProviderItemID)
    /// Downloads a track a reader screen drew: the track itself, since the reader's pages are not
    /// in any album list the source holds.
    case requestDownload(DulcetTrack)
    case downloadNow(DulcetTrack)
    /// Removes explicit downloads through the core offline ownership path.
    case removeDownloads([DulcetProviderItemID])
    /// Verifies stored download/cache files on disk (e.g. on foreground return).
    case verifyStoredDownloads
    /// Shows one library album from anywhere in the app.
    case showAlbum(DulcetProviderItemID)
    /// Shows one library artist from anywhere in the app.
    case showArtist(DulcetProviderItemID)
    case playbackControl(DulcetPlaybackControlIntent)
    case editQueue(DulcetQueueEditIntent)
    /// Sets the sleep timer, or cancels it with nil (spec §12.13).
    case setSleepTimer(DulcetSleepTimerChoice?)
    /// An edit the person tried that could not be made before it reached the queue -- a drop
    /// carrying nothing -- said out loud as a refused edit is.
    case reportRefusedQueueEdit
    /// The connection form as the person has edited it, before they ask to connect.
    case editAccountForm(DulcetAccountConnectRequest)
    case submitAccountConnection(DulcetAccountConnectRequest)
    case cancelAccountConnection
    case removeAccount
    case dismissAccountRemovalFailure
    /// Plays tracks a reader screen resolved: an album, a playlist, an artist, a search.
    case playTracks(DulcetPlaybackQueueIntent)
}

@MainActor
public protocol DulcetExternalPlaybackPreparing: AnyObject {
    func prepareForExternalPlayback()
}

/// The presentation boundary implemented by the deterministic fixture today and live data later.
///
/// Sources accept semantic user actions and can push replacement snapshots at any time. The
/// protocol deliberately has no fixture-state API, so a network-backed source does not need to
/// emulate capture scenarios.
@MainActor
public protocol DulcetDataSource: AnyObject {
    var currentSnapshot: DulcetSnapshot { get }
    var downloadsEnabled: Bool { get }
    var canDownload: Bool { get }
    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void)
    func send(_ action: DulcetPresentationAction)
}

public extension DulcetDataSource {
    var downloadsEnabled: Bool { false }
    var canDownload: Bool { downloadsEnabled }
}

/// Optional capability of a data source: where each track's download stands, read synchronously.
/// The answer is observable, so a row drawn before it was known (before the downloads were
/// reconciled, say) is drawn again when it differs. The handler has word of everything else.
@MainActor
public protocol DulcetDownloadStateReading: AnyObject {
    func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool
    func downloadState(for id: DulcetProviderItemID) -> DulcetDownloadState
    func setDownloadStateChangeHandler(_ handler: @escaping @MainActor () -> Void)
}

public extension DulcetDownloadStateReading {
    func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool { false }
}

/// Optional capability of a data source: answering, synchronously, whether an item the person
/// can see has a library page to go to. A view offers a "Go to" link only when this says yes, so
/// no link leads nowhere.
@MainActor
public protocol DulcetLibraryNavigating: AnyObject {
    func libraryArtistID(for credit: DulcetCredit) -> DulcetProviderItemID?
    func libraryAlbumID(for track: DulcetTrack) -> DulcetProviderItemID?
    var queueEditingEnabled: Bool { get }
}

/// A library page shown on top of the grid, as a navigation stack pushes it.
public enum DulcetLibraryRoute: Hashable, Sendable {
    case album(DulcetProviderItemID)
    case artist(DulcetProviderItemID)

    /// The page a snapshot shows on top of the library grid, if it shows one.
    public static func page(in snapshot: DulcetSnapshot) -> DulcetLibraryRoute? {
        guard snapshot.selectedDestination == .library else { return nil }
        switch snapshot.state {
        case .albumDetailMultiDisc:
            return snapshot.selectedAlbum.map { .album($0.id) }
        case .artistDetail:
            return snapshot.selectedArtist.map { .artist($0.id) }
        default:
            return nil
        }
    }
}

/// The places inside the library the reader draws (spec §16.18).
public enum DulcetLibrarySection: String, CaseIterable, Identifiable, Sendable {
    case home
    case albums
    case artists
    case genres
    case playlists
    case favourites

    public var id: String { rawValue }
}

/// A reader page pushed onto the Library stack. The store owns the stack, so a tab switched away
/// from and back shows the page it was left on.
/// Where a Back press in the Library landed: the page now on top (nil for the section at the
/// root) and the route that page had opened, whose item takes focus again on a remote.
public struct DulcetReaderReturn: Equatable, Sendable {
    public let page: DulcetReaderRoute?
    public let opened: DulcetReaderRoute
    /// The tile it was opened from, when that is known: the same album can stand in several places.
    var tile: UUID?
}

public enum DulcetReaderRoute: Hashable, Sendable {
    case section(DulcetLibrarySection)
    case album(DulcetProviderItemID)
    /// An album opened from Downloaded: its downloaded songs, the whole album one tap away.
    case downloadedAlbum(DulcetProviderItemID)
    case artist(DulcetProviderItemID)
    case artistTopSongs(DulcetProviderItemID)
#if os(macOS)
    /// All of an artist's releases of one kind: a shelf's "See All" on their page.
    case artistReleases(DulcetProviderItemID, group: String)
#endif
    case playlist(DulcetProviderItemID)
    case playlistFolder(DulcetProviderItemID)
    case genre(String)
    /// One album list in one order: a home row's "See All".
    case albumList(DulcetAlbumListType)
    case listenNowShelf(DulcetListenNowShelf)
    /// The songs of such a shelf as the mix its card on Home names.
    case mix(DulcetListenNowShelf)
    case songs
    case downloaded
    /// One of the lists Downloaded opens on iPhone and iPad.
    case downloadedSection(DulcetDownloadedSection)
    /// A My Library section, pushed by the compact Library root's rows.
    case myLibrarySection(DulcetMyLibrarySection)
    /// The same section of everything on the server.
    case serverSection(DulcetMyLibrarySection)
#if os(iOS)
    /// What My Library has of an artist, opened from its list of artists.
    case libraryArtist(DulcetProviderItemID)
#endif
#if !os(tvOS)
    case wishlist
    case discover(DulcetDiscoverDestination)
    /// All of a shelf whose music comes from outside, or a page opened from one.
    case discoverPage(DulcetDiscoverHomeRoute)
#endif
}

/// The sign-out offer for changes that have not reached the server (§14.7 step 2).
public struct DulcetSignOutOffer: Sendable, Hashable, Identifiable {
    public enum Phase: Sendable, Hashable {
        /// Asking what to do. `online` offers to send them first.
        case asking(online: Bool)
        /// Sending them; the offer stays up until the server answers.
        case sending
        /// The send could not reach the server; they are still unsent.
        case sendFailed
    }

    public let id: Int
    /// Nil when the count could not be read: the offer is still made, and says so.
    public let pendingCount: Int64?
    public let phase: Phase
}

@MainActor
@Observable
public final class DulcetPresentationStore {
    @ObservationIgnored private let source: any DulcetDataSource
    public var connectionsManager: (any DulcetAccountConnectionsManaging)?
    @ObservationIgnored private var isApplyingSourceSnapshot = false
#if os(macOS)
    /// Whether the Settings window is open, so account alerts present there instead of the main window.
    var settingsWindowOpen = false
#endif

    /// Reading the snapshot keeps account chrome invalidated by source publications.
    public var savedServers: [DulcetSavedServer] {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.savedServers ?? []
    }
    /// Whether Sign In Again can try what is saved once more, with nothing typed.
    var canTrySavedSignIn: Bool {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.canTrySavedSignIn(accountFormRequest) ?? false
    }
    var offersSignOutWhileRefused: Bool {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.offersSignOutWhileRefused ?? false
    }
    var canSignOut: Bool {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.canSignOut ?? snapshot.accountConnection.isConnected
    }
    public var pendingDownloadRemovalCount: Int? {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.pendingDownloadRemovalCount
    }
    public var pendingReplacementChanges: DulcetSignOutOffer? {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.pendingReplacementChanges
    }
    var downloadsOfAccount: Int { (source as? any DulcetSavedServerManaging)?.downloadsOfAccount ?? 0 }
    /// Read with the snapshot, which the retry publishes as `.connecting`.
    public var quietReconnectServerName: String? {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.quietReconnectServerName
    }
    public func addServer() { (source as? any DulcetSavedServerManaging)?.addServer() }
    func accountPageClosed() {
        accountPagesClosed += 1
        (source as? any DulcetSavedServerManaging)?.accountPageClosed()
    }
    func besideSaved(_ joined: DulcetAccountConnectRequest) async -> DulcetJoinedAccount {
        await (source as? any DulcetSavedServerManaging)?.besideSaved(joined) ?? .init(joined)
    }
    /// Signs in with what another device handed over.
    func signIn(_ account: DulcetJoinedAccount) {
        fillIn(account)
        submitAccountConnection()
    }
    public func selectSavedServer(_ id: String) {
        (source as? any DulcetSavedServerManaging)?.selectSavedServer(id)
    }
#if os(macOS)
    /// The account page can stand in the main window and in Settings at once. Questions and pages come up where somebody last did something.
    var accountInSettings = false
#endif
    public var plainHTTPOffer: String? {
        _ = snapshot
        return (source as? any DulcetSavedServerManaging)?.plainHTTPOffer
    }
    public func answerPlainHTTPOffer(connect: Bool) { (source as? any DulcetSavedServerManaging)?.answerPlainHTTPOffer(connect: connect) }
    public func confirmServerReplacement() { (source as? any DulcetSavedServerManaging)?.confirmServerReplacement() }
    public func sendChangesThenConfirmReplacement() { (source as? any DulcetSavedServerManaging)?.sendChangesThenConfirmReplacement() }
    public func cancelServerReplacement() { (source as? any DulcetSavedServerManaging)?.cancelServerReplacement() }

    /// What the source published last.
    ///
    /// A playback tick -- a publication that moves only `nowPlaying.elapsed`, twice a second
    /// while music plays -- updates this in place without notifying the views that read it.
    /// Notifying them re-evaluated every screen that reads the snapshot, Listen Now and each of
    /// its covers included, and made scrolling hitch while a song played. So a read here at the
    /// moment of an action (seek back, seek forward) always gets the live position, and a view
    /// that draws the position reads ``playbackElapsed`` instead, which ticks do notify.
    public var snapshot: DulcetSnapshot {
        access(keyPath: \.snapshot)
        return storedSnapshot
    }
    @ObservationIgnored private var storedSnapshot: DulcetSnapshot

    /// The playing track's position, live: the one store value a playback tick changes. Only a
    /// view that draws the time should read it, because each tick re-evaluates its readers (see
    /// ``DulcetLivePlaybackTime``). Zero when nothing is playing.
    public var playbackElapsed: Duration {
        access(keyPath: \.playbackElapsed)
        return storedSnapshot.nowPlaying?.elapsed ?? .zero
    }

    /// The queue's current track, the one thing a listing's row needs from playback. Only a
    /// publication that moves the queue to another track notifies its readers. A row that read
    /// the snapshot for it was drawn again by every other playback publication -- a duration or
    /// seekability update, a phase change, a republish -- and each one re-evaluated every track
    /// row alive in every tab while music played, Listen Now's scrolling hitching with them.
    var nowPlayingTrackID: DulcetProviderItemID? {
        access(keyPath: \.nowPlayingTrackID)
        return storedSnapshot.nowPlaying?.current.id
    }
    /// The current track where a streaming service plays it.
    var nowPlayingStreamed: DulcetTrack? {
        access(keyPath: \.nowPlayingTrackID)
        return storedSnapshot.nowPlaying.flatMap { $0.current.streamed == nil ? nil : $0.current }
    }
    // A page's Play button follows only the collection or song it represents. Moving to
    // another song on the same album leaves the album's button alone.
    private var playingSong: DulcetPlayTarget?
    private var playingCollection: DulcetPlayTarget?

    // What every cover, page and tab asks of the snapshot, each notifying only when it changes itself.
    // Read from the snapshot, a change of songs drew all of a hidden Home and its covers again.
    private(set) var accountConnected: Bool
    private(set) var accountIsConnecting: Bool
    private(set) var accountFailed: Bool
    private var hasPlayer: Bool
    private var playbackFailed: Bool

    public private(set) var selectedDestination: DulcetSidebarDestination {
        didSet {
            navigationWrite(oldDestination: oldValue)
#if os(macOS)
            if selectedDestination != oldValue { pageChanged(from: oldValue) }
#endif
        }
    }
    /// Set by the search command and cleared by the search field once it has taken focus. A
    /// request, not a focus state: the field may not exist yet when the command arrives.
    public private(set) var searchFocusRequested = false
    /// Counts the times a search result was used and the keyboard should give way to the screen
    /// the result opened: the mini player for a song, the page for an album or artist. A count,
    /// not a flag, so each use is seen by whatever holds the field's focus, however many times
    /// the keyboard has come back between them.
    public private(set) var searchKeyboardDismissals = 0
    /// The words last sent off with Search or picked from the offered ones. While the field holds others, the person is typing.
    private var searchedWords = ""
    var isTypingSearch: Bool { !searchQuery.isEmpty && searchQuery != searchedWords }
    /// The library pages open on top of the grid, outermost first: the Library destination's own
    /// navigation stack.
    ///
    /// Kept here rather than derived from the snapshot, because a snapshot describes one
    /// destination at a time. A person who opens an album, looks something up in Search and comes
    /// back expects to find the album, as every tab bar and sidebar keeps each place as it was
    /// left -- deriving the stack from the snapshot reset it to the grid on every return.
    public private(set) var libraryPath: [DulcetLibraryRoute] = []
    /// The reader's Library stack, outermost first, while the reader draws the library.
    @ObservationIgnored var discoverSongsPlaying: Task<Void, Never>?
    @ObservationIgnored var discoverLibraryLookup: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored var discoverLibraryLookupID: UUID?
    public private(set) var myLibrarySection: DulcetMyLibrarySection = .recent
    public func selectMyLibrarySection(_ section: DulcetMyLibrarySection) {
        let previousWriter = navigationWriter
        navigationWriter = "selectMyLibrarySection"
        defer { navigationWriter = previousWriter }
        navigate(to: .library)
        readerPath = [.myLibrarySection(section)]
        readerReturn = nil
        readerArrival = nil
        myLibrarySection = section
    }
    private var requestedBrowse = false
    private var savedReaderPaths: [DulcetSidebarDestination: [DulcetReaderRoute]] = [:] {
        didSet { navigationWrite(oldSavedPaths: String(describing: oldValue)) }
    }
    /// Whether a sidebar lists Library's own pages, as the Mac's does. Library then has no page of
    /// its own: its path starts with the chosen row's page and is never empty, each row keeps the
    /// pages opened on it, and the player covers the place it was opened from.
    public var sidebarListsLibrary = false {
        didSet {
            if sidebarListsLibrary, selectedDestination == .library, readerPath.isEmpty {
                readerPath = storedReaderPath(.library)
            }
        }
    }
#if os(macOS) || os(iOS)
    /// The iPad's sidebar opened, or folded into the tab bar, whose Library is a page of its own. The
    /// page showing stays: a row's page is one step into Library there, and Library's own first page
    /// already shows what Recently Added does.
    func sidebarBeganListingLibrary(_ lists: Bool) {
        guard lists != sidebarListsLibrary, readerOwnsLibrary || !lists else { return }
        let previousWriter = navigationWriter
        navigationWriter = "sidebarBeganListingLibrary"
        defer { navigationWriter = previousWriter }
        let recent = DulcetReaderRoute.myLibrarySection(.recent)
        let path = selectedDestination == .library ? readerPath : savedReaderPaths[.library] ?? []
        let kept = lists
            ? (path.first.map(\.isSidebarPage) == true ? path : [recent] + path)
            : (path.first == recent ? Array(path.dropFirst()) : path)
        if !lists { libraryRowPaths = [:] }
        if selectedDestination == .library { readerPath = kept } else { savedReaderPaths[.library] = kept }
        sidebarListsLibrary = lists
    }
#endif
    /// The pages left open on the sidebar's Library rows, by the page each row opens.
    private var libraryRowPaths: [DulcetReaderRoute: [DulcetReaderRoute]] = [:]
    /// The place the player was opened from, while it shows.
    public private(set) var placeBehindPlayer: DulcetSidebarDestination?
    /// Apple TV only: the player of a song that has just been started lies over the page it was started
    /// from. Chosen on the bar, the player is a section like the others.
    private(set) var playerCoversPage = false
    /// Apple TV only: an album or artist opened in the player that was chosen on the bar lies on the player,
    /// so bar and remote stay in its section. It is a page of Library's like any other; so many lie under it.
    private var pagesUnderPlayer: Int?
#if os(tvOS)
    /// The section the bar shows: while the player covers a page, that page's.
    var sectionOnBar: DulcetSidebarDestination {
        if pagesUnderPlayer != nil { return .nowPlaying }
        return playerCoversPage ? placeBehindPlayer ?? selectedDestination : selectedDestination
    }

    /// The pages a section's stack shows on its first one.
    func pagesOnStack(of destination: DulcetSidebarDestination) -> [DulcetReaderRoute] {
        // Without an account a section is the one page that asks for it.
        guard readerOwnsLibrary else { return [] }
        guard destination == .library || destination == .nowPlaying else { return readerPath(for: destination) }
        let pages = readerPath(for: .library), under = pagesUnderPlayer ?? pages.count
        return destination == .nowPlaying ? Array(pages.dropFirst(under))
            : Array(pages.prefix(under).dropFirst(libraryRow == nil ? 0 : 1))
    }

    /// The remote's Back, or a link, changed what a section's stack shows.
    func stackShows(_ pages: [DulcetReaderRoute], in destination: DulcetSidebarDestination) {
        guard destination == sectionOnBar, isReaderDestination else { return }
        receiveReaderPathFromStack(to: Array(readerPath.dropLast(pagesOnStack(of: destination).count)) + pages)
    }
#endif

    private func storedReaderPath(_ destination: DulcetSidebarDestination) -> [DulcetReaderRoute] {
        if let path = savedReaderPaths[destination] { return path }
        return destination == .library && sidebarListsLibrary ? [.myLibrarySection(.recent)] : []
    }

    /// The sidebar row Library is showing, which is the first page of its stack.
    var libraryRow: DulcetReaderRoute? {
        sidebarListsLibrary && readerOwnsLibrary ? readerPath(for: .library).first : nil
    }

    /// How many of the showing destination's pages Back leaves alone.
    private var firstPageCount: Int { sidebarListsLibrary && selectedDestination == .library ? 1 : 0 }

    /// Opens a row the sidebar lists under Library: with the pages left open on it, or at its first
    /// page when it is the row already showing or `atFirstPage` asks for that.
    func openLibraryRow(_ row: DulcetReaderRoute, atFirstPage: Bool = false) {
        guard !isApplyingSourceSnapshot else { return }
        let previousWriter = navigationWriter
        navigationWriter = "openLibraryRow"
        defer { navigationWriter = previousWriter }
        let returnsToFirstPage = atFirstPage || (selectedDestination == .library && readerPath.first == row)
        if selectedDestination != .library { selectDestination(.library) }
        if let left = readerPath.first, left != row { libraryRowPaths[left] = readerPath }
        if returnsToFirstPage {
            readerPath = [row]
        } else if readerPath.first != row {
            readerPath = libraryRowPaths[row] ?? [row]
        }
        readerReturn = nil
        readerArrival = nil
    }

#if os(tvOS)
    /// A row of Library's column was pressed: its page shows, and the remote goes on in it.
    func enterLibraryRow(_ row: DulcetReaderRoute) {
        openLibraryRow(row, atFirstPage: true)
        readerArrival = row
    }
#endif

    /// Leaves the player for the place it was opened from, as it was left.
    func leavePlayer() {
        guard selectedDestination == .nowPlaying else { return }
        selectDestination(placeBehindPlayer ?? .listenNow)
    }
    var discoverNavigation = DulcetDiscoverNavigation()
    var wishlistScrollKey: String?
    #if !os(tvOS)
    public func openWishlist(rowKey: String? = nil) {
        wishlistScrollKey = rowKey
        showReaderPage(.wishlist)
    }
    #endif
    public func resetReaderNavigation() {
        discoverNavigation.close()
        searchScope = .server
        wishlistScrollKey = nil
        let previousWriter = navigationWriter
        navigationWriter = "resetReaderNavigation"
        defer { navigationWriter = previousWriter }
        discoverLibraryLookupID = nil
        discoverLibraryLookup?.cancel(); discoverLibraryLookup = nil
        myLibrarySection = .recent
        librarySection = .home
        savedReaderPaths = [:]
        pagesUnderPlayer = nil
        libraryRowPaths = [:]
        readerPath = storedReaderPath(selectedDestination)
        readerReturn = nil
        readerArrival = nil
        requestedBrowse = false
        if selectedDestination == .browse { selectDestination(.library) }
#if os(macOS)
        restoreSidebarRow()
#endif
    }
    public var myLibraryAvailable: Bool { librarySession?.myLibrary.availability == .available }
    /// There are two libraries, the person's own and the server's, so the server's music is named and added apart.
    public var libraryIsPicked: Bool { myLibraryAvailable }
    /// Server Library has a list of playlists beside My Library's.
    public var hasServerPlaylists: Bool { myLibraryAvailable && librarySession?.myLibrary.hasServerPlaylists == true }
    /// The person may put playlists in the Server Library.
    public var publishesPlaylists: Bool { hasServerPlaylists && librarySession?.myLibrary.publishesPlaylists == true }
#if os(macOS) || os(iOS)
    /// What is folded in the sidebar and on the Library page, kept on this device.
    var foldedLists = DulcetFoldedLists.saved
    var openFolders = DulcetFoldedLists.openFolders
#if os(macOS)
    /// The Mac's sidebar has settled which lists start open, for a person who has not folded any.
    @ObservationIgnored var hasFittedSidebar = false
#endif
#endif
    /// Which of its two libraries Search shows. Kept here with the query, because a
    /// window that changes width can rebuild Search's views.
    var searchScope = DulcetLibraryPlace.server
    /// Whether Search keeps its own stack of reader pages, as a phone's tab does: a result opens
    /// inside Search, Back returns to the same results, and the pages stay when the person goes
    /// to another tab and comes back. Every shell sets it for good, whatever the window's width:
    /// turning it off drops the open pages.
    public var searchKeepsPages = false {
        didSet {
            guard searchKeepsPages != oldValue, !searchKeepsPages else { return }
            savedReaderPaths[.search] = nil
            if selectedDestination == .search { readerPath = [] }
        }
    }
    /// Whether `destination` keeps a stack of reader pages in the store.
    func keepsReaderPages(_ destination: DulcetSidebarDestination) -> Bool {
        switch destination {
        case .listenNow, .library, .browse, .radio: true
        case .search: searchKeepsPages
        default: false
        }
    }
    public var isReaderDestination: Bool { keepsReaderPages(selectedDestination) }
    public func destinations(_ base: [DulcetSidebarDestination]) -> [DulcetSidebarDestination] {
        var result: [DulcetSidebarDestination] = []
        for destination in base {
            if !result.contains(destination) { result.append(destination) }
            if destination == .library, !base.contains(.browse) { result.append(.browse) }
        }
        return result
    }
    public private(set) var readerPath: [DulcetReaderRoute] = [] {
        didSet {
            navigationWrite(oldPath: String(describing: oldValue))
#if os(macOS)
            if readerPath != oldValue { leavePage() }
#endif
        }
    }
#if os(iOS)
    @ObservationIgnored let connectionNotice = DulcetConnectionNotice()
#endif
#if os(macOS)
    /// The song selected on the page that is showing.
    @ObservationIgnored let songSelection = DulcetMacSongSelection()
    /// Called before the views of another page replace the ones showing.
    @ObservationIgnored var pageWillShow: (() -> Void)?
    /// The place whose selection waits under the player.
    @ObservationIgnored private var coveredPlace: DulcetSidebarDestination?
    private func pageChanged(from old: DulcetSidebarDestination) {
        if selectedDestination == .nowPlaying {
            coveredPlace = old
            songSelection.cover()
            pageWillShow?()
        } else if old == .nowPlaying, selectedDestination == coveredPlace {
            songSelection.uncover()
            pageWillShow?()
        } else {
            leavePage()
        }
    }
    private func leavePage() {
        songSelection.clear()
        pageWillShow?()
    }
    var findInPage: DulcetMacFindInPage?
    /// Counts View > Refresh; the page on screen answers a change.
    var pageRefreshes = 0
    /// How many pages on screen answer it.
    var refreshablePages = 0
    /// Dulcet's own volume on the Mac.
    @ObservationIgnored public let playerVolume = DulcetMacPlayerVolume()
    @ObservationIgnored public let songInfo = DulcetMacSongInfo()
    /// What the player bar has open beside the page.
    var sidePanel: DulcetMacSidePanel?
    /// What the player shows beside its song, and what a key asked it to show or hide.
    var playerPanel: DulcetMacSidePanel?
    var askedPlayerPanel: DulcetMacSidePanel?
    /// What the window remembers between launches, installed by the app that keeps it.
    @ObservationIgnored public var sidebarMemory: DulcetMacSidebarMemory?
    @ObservationIgnored var hasRestoredSidebar = false
#endif
#if os(macOS) || os(iOS)
    /// The song whose share sheet is up.
    var songShare: DulcetSongShare?
    /// What the menu bar and the sidebar ask for a playlist, answered by the window's dialogs.
    private(set) var playlistDialogs = DulcetMacPlaylistDialogState()
    var accountPresentationID: ObjectIdentifier { ObjectIdentifier(playlistDialogs) }
#endif
    @ObservationIgnored private var navigationWriter = "initialization"

    private func navigationWrite(oldDestination: DulcetSidebarDestination? = nil,
                                 oldPath: String? = nil, oldSavedPaths: String? = nil) {
        DulcetUIProofMarkers.navigation(writer: navigationWriter,
            oldDestination: String(describing: oldDestination ?? selectedDestination),
            newDestination: String(describing: selectedDestination),
            oldPath: oldPath ?? String(describing: readerPath), newPath: String(describing: readerPath),
            detail: "savedOld=\(oldSavedPaths ?? String(describing: savedReaderPaths));savedNew=\(savedReaderPaths)")
    }

    func navigationBindingReceipt(_ writer: String, oldPath: String, newPath: String, outcome: String) {
        DulcetUIProofMarkers.navigation(writer: writer,
            oldDestination: String(describing: selectedDestination), newDestination: String(describing: selectedDestination),
            oldPath: oldPath, newPath: newPath, detail: outcome)
    }

    /// Hidden tabs keep their own path, so switching away does not pop their destination views.
    func readerPath(for destination: DulcetSidebarDestination) -> [DulcetReaderRoute] {
        guard keepsReaderPages(destination) else { return [] }
        return selectedDestination == destination ? readerPath : storedReaderPath(destination)
    }
    /// The library section at the root of the reader's stack: the sidebar's and the TV bar's
    /// selection. The phone's root is always Home, with the other sections pushed from it.
    public private(set) var librarySection: DulcetLibrarySection = .home
    /// The sign-out offer on screen, if one is.
    public private(set) var signOutOffer: DulcetSignOutOffer?
    @ObservationIgnored private var signOutOfferSequence = 0
    @ObservationIgnored private var signOutOwner: String?
    private var signOutAccountID: String? {
        (source as? any DulcetSavedServerManaging)?.signOutAccountID ?? librarySession?.account?.providerInstanceID
    }
    /// The lock screen's heart, kept for the store's lifetime by the app that installs it.
    @ObservationIgnored public var likeCommandDriver: DulcetLikeCommandDriver?
#if os(iOS) || os(macOS)
    /// The ways to support Dulcet (spec §18.13), installed at launch. Without one Settings says
    /// nothing about it.
    @ObservationIgnored public var support: DulcetSupportModel?
    /// The server's own settings, for an administrator. Without one Settings says nothing about them.
    @ObservationIgnored public var serverAdmin: DulcetServerAdminModel?
#endif
    /// Getting in with a signed-in device and letting others in, installed by the production composition.
    @ObservationIgnored public var joining: DulcetJoinModel?
    /// The device's streaming-quality setting (spec §12.5), installed by the production
    /// composition. Without one the settings screen offers no choice.
    @ObservationIgnored public var streamingQualitySetting: (any DulcetStreamingQualitySetting)? {
        didSet { streamingQuality = streamingQualitySetting?.preference }
    }
    /// The streaming-quality choice as saved; nil where the setting is not installed.
    public private(set) var streamingQuality: DulcetStreamingQualityPreference?
    /// The device's download-quality setting (spec §14.5), installed by the production
    /// composition on platforms that keep downloads. Without one the Downloads row is omitted.
    @ObservationIgnored public var downloadQualitySetting: (any DulcetDownloadQualitySetting)? {
        didSet { downloadQuality = downloadQualitySetting?.quality }
    }
    /// The download-quality choice as saved; nil where the setting is not installed.
    public private(set) var downloadQuality: DulcetDownloadQuality?
    /// The device's Dolby Atmos setting (spec §29.4), installed by the production composition.
    /// Without one the settings screen offers no choice.
    @ObservationIgnored public var dolbyAtmosSetting: (any DulcetDolbyAtmosSetting)? {
        didSet { dolbyAtmos = dolbyAtmosSetting?.mode }
    }
    /// The Dolby Atmos choice as saved; nil where the setting is not installed.
    public private(set) var dolbyAtmos: DulcetDolbyAtmosMode?
    /// The device's AutoPlay and crossfade settings, installed by the production composition.
    /// Without one neither the AutoPlay toggle nor the crossfade choice is offered.
    @ObservationIgnored public var listeningSetting: (any DulcetListeningSetting)? {
        didSet { listening = listeningSetting?.listeningPreference }
    }
    /// The listening settings as saved; nil where they are not installed.
    public private(set) var listening: DulcetListeningPreference?
    #if os(iOS) || os(macOS)
    /// Listening with others (SharePlay), installed by the production composition.
    @ObservationIgnored public var listenTogether: DulcetListening?
    #endif
    /// The failure the person dismissed from the now-playing bar. Only that failure stays away:
    /// it is forgotten when playback does anything else -- however that was started, the lock
    /// screen and a headset included -- and whenever the person starts something through the
    /// store, even when that fails too with no moment in between; and a different failure is not
    /// it, so it shows. It is kept by identity, so a queue edit that changes what Skip can do
    /// does not bring back a failure the person put away.
    private var dismissedPlaybackFailure: DulcetFailedPlayback.Identity?
    /// Whether the failure showing is the one the person dismissed.
    public var playbackFailureDismissed: Bool {
        guard snapshot.playbackFailed, let dismissedPlaybackFailure else { return false }
        return dismissedPlaybackFailure == (snapshot.playbackFailure ?? .undescribed).identity
    }
    public var downloadsEnabled: Bool { source.downloadsEnabled }
    public var canDownload: Bool {
        _ = downloadStateRevision
        return downloadsEnabled && source.canDownload
    }
    var offersOfflineStorage: Bool { downloadsEnabled && source is any DulcetOfflineLibraryControlling }
    var hasStoppedDownloads: Bool {
        canDownload && (source as? any DulcetOfflineLibraryControlling)?.hasStoppedDownloads == true
    }
    func retryStoppedDownloads() {
        (source as? any DulcetOfflineLibraryControlling)?.retryStoppedDownloads()
    }
    var downloadsLackSpace: Bool {
        canDownload && (source as? any DulcetOfflineLibraryControlling)?.downloadsLackSpace == true
    }
    var downloadsLibraryAdditions: Bool {
        canDownload && (source as? any DulcetOfflineLibraryControlling)?.downloadsLibraryAdditions == true
    }
    public var offlineLibraryStorage: DulcetOfflineLibraryStorage? {
        let revision = downloadStateRevision
        guard downloadsEnabled, let source = source as? any DulcetOfflineLibraryControlling else { return nil }
        // The answer counts every download and looks at its files, and a page asks once for each of its lines.
        if let known = storageRead, known.revision == revision, ContinuousClock.now - known.at < .seconds(1) { return known.storage }
        let storage = source.offlineLibraryStorage
        storageRead = (revision, .now, storage)
        return storage
    }
    @ObservationIgnored private var storageRead: (revision: Int, at: ContinuousClock.Instant, storage: DulcetOfflineLibraryStorage)?
    public func setAutomaticDownloadsEnabled(_ enabled: Bool) {
        #if DEBUG
        // State-only receipt: never log account identifiers, addresses or credentials.
        NSLog("Dulcet offline setting input=\(enabled) controller=\(source is any DulcetOfflineLibraryControlling)")
        #endif
        (source as? any DulcetOfflineLibraryControlling)?.setAutomaticDownloadsEnabled(enabled)
        storageRead = nil
    }
    public func setDownloadAtmos(_ enabled: Bool) {
        (source as? any DulcetOfflineLibraryControlling)?.setDownloadAtmos(enabled)
        storageRead = nil
    }
    public func setAutomaticDownloadsOnCellular(_ enabled: Bool) {
        (source as? any DulcetOfflineLibraryControlling)?.setAutomaticDownloadsOnCellular(enabled)
        storageRead = nil
    }
    /// One playlist's download; nil where this device keeps no downloads (spec §14.5.2).
    public func playlistDownload(for playlistID: DulcetProviderItemID) -> DulcetPlaylistDownload? {
        _ = downloadStateRevision
        guard downloadsEnabled else { return nil }
        return (source as? any DulcetPlaylistDownloading)?.playlistDownload(playlistID.rawID)
    }
    public var offersPlaylistDownloads: Bool { downloadsEnabled && source is any DulcetPlaylistDownloading }
    public func downloadPlaylistNow(_ playlistID: DulcetProviderItemID) {
        (source as? any DulcetPlaylistDownloading)?.downloadPlaylistNow(playlistID.rawID)
    }
    public func setPlaylistDownload(_ playlistID: DulcetProviderItemID, wanted: Bool) {
        (source as? any DulcetPlaylistDownloading)?.setPlaylistDownload(playlistID.rawID, wanted: wanted)
    }
    public func setStreamingCacheBudgetBytes(_ bytes: Int64) {
        (source as? any DulcetOfflineLibraryControlling)?.setStreamingCacheBudgetBytes(bytes)
        storageRead = nil
    }
    public func clearStreamingCache() {
        (source as? any DulcetOfflineLibraryControlling)?.clearStreamingCache()
        storageRead = nil
    }

    public var searchQuery: String {
        didSet {
            guard !isApplyingSourceSnapshot, searchQuery != oldValue else { return }
            source.send(.updateSearchQuery(searchQuery))
        }
    }
    public var accountServerURL: String {
        didSet { formEdited(accountServerURL != oldValue) }
    }
    public var accountUsername: String {
        didSet { formEdited(accountUsername != oldValue) }
    }
    public var accountPassword: String {
        didSet { formEdited(accountPassword != oldValue) }
    }
    public var accountAllowLocalHTTP: Bool {
        didSet { formEdited(accountAllowLocalHTTP != oldValue) }
    }

    /// Tells the source what the person has typed, so what it does next -- a retry it would
    /// make on its own -- can answer to the form as it now is.
    private func formEdited(_ changed: Bool) {
        guard changed, !isApplyingSourceSnapshot else { return }
        source.send(.editAccountForm(accountFormRequest))
    }

    var accountFormRequest: DulcetAccountConnectRequest {
        DulcetAccountConnectRequest(
            serverURL: accountServerURL,
            username: accountUsername,
            password: accountPassword,
            allowLocalHTTP: accountAllowLocalHTTP
        )
    }

    public init(source: any DulcetDataSource) {
        self.source = source
        let initialSnapshot = source.currentSnapshot
        storedSnapshot = initialSnapshot
        playingSong = initialSnapshot.nowPlaying?.playingSong
        playingCollection = initialSnapshot.nowPlaying?.playingCollection
        accountConnected = initialSnapshot.accountConnected
        accountIsConnecting = initialSnapshot.accountConnection == .connecting
        accountFailed = initialSnapshot.accountFailed
        hasPlayer = initialSnapshot.hasPlayer
        playbackFailed = initialSnapshot.playbackFailed
        selectedDestination = initialSnapshot.selectedDestination
        libraryPath = DulcetLibraryRoute.page(in: initialSnapshot).map { [$0] } ?? []
        searchQuery = initialSnapshot.searchQuery
        accountServerURL = initialSnapshot.accountForm.serverURL
        accountUsername = initialSnapshot.accountForm.username
        accountPassword = initialSnapshot.accountForm.password
        accountAllowLocalHTTP = initialSnapshot.accountForm.allowLocalHTTP

#if os(macOS) || os(iOS)
        // The library window can be closed when the account changes.
        librarySession?.onAccountChange = { [weak self] in
            guard let self else { return }
            playlistDialogs = DulcetMacPlaylistDialogState()
            songShare = nil
#if os(macOS)
            songInfo.shown = nil
            songSelection.clear()
            serviceHint.isConnecting = false
            serviceHint.follow(nil, in: self)
            signOutOffer = nil
#endif
        }
#endif
        (source as? DulcetAccountDataSource)?.onQueueRemoved = { [weak self] id in
            if self?.queueFeeder.provider == id { self?.queueFeeder.stop() }
        }
        source.setSnapshotHandler { [weak self] snapshot in
            self?.receive(snapshot)
        }
        (source as? any DulcetDownloadStateReading)?.setDownloadStateChangeHandler { [weak self] in
            self?.downloadStateRevision &+= 1
        }
        (source as? any DulcetArtworkLoading)?.setArtworkReplacedHandler { [weak self] in
            self?.artworkRevision &+= 1
        }
    }

    /// Bumped when a picture already on screen has been replaced, such as a made cover by the real
    /// one; artwork views ask again, and an unchanged picture answers from memory.
    private(set) var artworkRevision = 0
    /// Counts when the stored cover of the song in the player came in. The mini player may be drawn before it is read.
    var playerCoverArrivals = 0

    /// Bumped whenever the source says something about the downloads may have changed: what a playlist
    /// has, the space they take. A song's own state is watched by itself (`downloadState(for:)`).
    private(set) var downloadStateRevision = 0

    /// Where this track's download stands now: the source's answer where it keeps downloads,
    /// otherwise what the track itself carries.
    public func downloadState(for track: DulcetTrack) -> DulcetDownloadState {
        let state = (source as? any DulcetDownloadStateReading)?.downloadState(for: track.id) ?? track.downloadState
        if state == .notDownloaded || state.isLocallyPlayable || state == .missingFile || canDownload { return state }
        return .notDownloaded
    }

    func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool {
        _ = downloadStateRevision
        return (source as? any DulcetDownloadStateReading)?.albumHasDownloadsWaitingForWiFi(albumID) == true
    }

    /// Downloads a track wherever it is drawn (spec §14.5).
    public func requestDownload(_ track: DulcetTrack, downloadNow: Bool = false) {
        source.send(downloadNow ? .downloadNow(track) : .requestDownload(track))
    }

    /// Removes one explicit download through the core offline ownership path.
    public func removeDownload(_ id: DulcetProviderItemID) {
        source.send(.removeDownloads([id]))
    }

    /// Removes explicit downloads for several tracks (such as an album) through the core path.
    public func removeDownloads(_ ids: [DulcetProviderItemID]) {
        guard !ids.isEmpty else { return }
        source.send(.removeDownloads(ids))
    }

    /// Checks stored downloaded files on disk and surfaces any missing files before playback.
    public func verifyStoredDownloads() {
        source.send(.verifyStoredDownloads)
    }

    /// Shows a destination's root: Library's grid, whatever was open on top of it.
    public func selectDestination(_ destination: DulcetSidebarDestination) {
        let previousWriter = navigationWriter
        navigationWriter = "selectDestination"
        defer { navigationWriter = previousWriter }
        guard !isApplyingSourceSnapshot else {
            navigationBindingReceipt("selectDestination.guard", oldPath: String(describing: readerPath),
                newPath: String(describing: readerPath), outcome: "drop:applyingSourceSnapshot requested=\(destination)")
            return
        }
#if os(tvOS)
        let leavesAccountPage = selectedDestination == .settings && destination != .settings
#elseif os(macOS)
        let leavesAccountPage = selectedDestination == .settings && destination != .settings && !settingsWindowOpen
#endif
        leavePlace(for: destination)
        requestedBrowse = destination == .browse
        selectedDestination = destination
        source.send(.selectDestination(destination == .browse ? .library : destination))
#if !os(iOS)
        // There it is a sheet over the section.
        if leavesAccountPage { accountPageClosed() }
#endif
    }

    /// Keeps the showing destination's pages and brings back the ones `destination` was left with.
    private func leavePlace(for destination: DulcetSidebarDestination) {
        if destination != .nowPlaying, destination != .library { closePagesOnPlayer() }
        // A tile for the same album in the next section isn't the one Back returned to.
        if destination != selectedDestination { readerReturn = nil }
        if isReaderDestination { savedReaderPaths[selectedDestination] = readerPath }
        if keepsReaderPages(destination) { readerPath = storedReaderPath(destination) }
#if os(tvOS)
        // Only a song that starts brings the player up without the bar.
        if destination != .nowPlaying || selectedDestination != .nowPlaying {
            playerCoversPage = destination == .nowPlaying && isApplyingSourceSnapshot && readerOwnsLibrary
        }
#endif
        if destination != .nowPlaying {
            placeBehindPlayer = nil
        } else if selectedDestination != .nowPlaying {
            placeBehindPlayer = selectedDestination
        }
    }

    /// What was opened in the player goes with it. False when there is nothing.
    @discardableResult private func closePagesOnPlayer() -> Bool {
        guard let under = pagesUnderPlayer else { return false }
        pagesUnderPlayer = nil
        let pages = Array(readerPath(for: .library).prefix(under))
        if selectedDestination == .library { readerPath = pages } else { savedReaderPaths[.library] = pages }
        return true
    }

    /// Chooses a top-level destination the way a tab bar or a sidebar does. Coming back to
    /// Library shows it as it was left -- the album or artist that was open is open again -- and
    /// choosing the destination already showing returns it to its root, as tapping the current
    /// tab does.
    public func navigate(to destination: DulcetSidebarDestination) {
        let previousWriter = navigationWriter
        navigationWriter = "navigate(to:)"
        defer { navigationWriter = previousWriter }
        guard !isApplyingSourceSnapshot else {
            navigationBindingReceipt("navigate(to:).guard", oldPath: String(describing: readerPath),
                newPath: String(describing: readerPath), outcome: "drop:applyingSourceSnapshot requested=\(destination)")
            return
        }
        let wasOnPlayer = closePagesOnPlayer()
        if keepsReaderPages(destination), readerOwnsLibrary {
            // The reader's pages are the store's own; the source is told only the destination.
            if selectedDestination == destination, !wasOnPlayer {
                readerPath = Array(readerPath.prefix(firstPageCount))
                readerReturn = nil
                readerArrival = nil
            }
            selectDestination(destination)
            return
        }
        if destination == .library, selectedDestination != .library, let page = libraryPath.last {
            selectedDestination = .library
            show(page)
            return
        }
        if destination == .library, selectedDestination == .library {
            libraryPath = []
        }
        selectDestination(destination)
    }

    /// A Library shortcut always goes to the catalog section, including after leaving Browse
    /// on an artist or album. The regular Browse tab still remembers its current page.
    func showServerAlbums() {
        showServerSection(.albums, writer: "showServerAlbums")
    }

    func showServerArtists() {
        showServerSection(.artists, writer: "showServerArtists")
    }

    private func showServerSection(_ section: DulcetLibrarySection, writer: String) {
        let previousWriter = navigationWriter
        navigationWriter = writer
        defer { navigationWriter = previousWriter }
        guard !isApplyingSourceSnapshot, readerOwnsLibrary else { return }
        if selectedDestination != .browse { selectDestination(.browse) }
        let route = DulcetReaderRoute.section(section)
        readerReturn = nil
        readerArrival = route
        readerPath = [route]
    }

    /// The back button or the edge swipe left the library stack at `path`, a prefix of the one
    /// it held. The store is asked for the page now on top, or for the grid.
    public func popLibrary(to path: [DulcetLibraryRoute]) {
        guard !isApplyingSourceSnapshot,
              path.count < libraryPath.count,
              Array(libraryPath.prefix(path.count)) == path else { return }
        libraryPath = path
        if let page = path.last {
            show(page)
        } else {
            selectDestination(.library)
        }
    }

    private func show(_ page: DulcetLibraryRoute) {
        switch page {
        case let .album(id): source.send(.showAlbum(id))
        case let .artist(id): source.send(.showArtist(id))
        }
    }

    func fillIn(_ account: DulcetJoinedAccount) {
        if let manager = source as? any DulcetSavedServerManaging { return manager.willTry(account) }
        fillIn(account.request)
    }

    func fillIn(_ request: DulcetAccountConnectRequest) {
        accountServerURL = request.serverURL
        accountUsername = request.username
        accountPassword = request.password
        accountAllowLocalHTTP = request.allowLocalHTTP
    }

    func submitDemo(_ request: DulcetAccountConnectRequest) {
        // Keep the previous form intact in the submission snapshot in case the guest cancels.
        if let account = source as? DulcetAccountDataSource { account.submitDemo(request) }
        else { source.send(.submitAccountConnection(request)) }
    }

    public func submitAccountConnection() {
        source.send(.submitAccountConnection(accountFormRequest))
    }

    /// Try Again beside the music means the account that is open here, also while another sign-in is being typed in a Mac's Settings.
    func reconnectAccount() {
        if (source as? any DulcetSavedServerManaging)?.reconnectOpenAccount() != true { submitAccountConnection() }
    }

    public func cancelAccountConnection() {
        source.send(.cancelAccountConnection)
    }

    /// Saves a streaming-quality choice. It applies from the next item played; what is playing
    /// is never restarted for it.
    public func setStreamingQuality(_ preference: DulcetStreamingQualityPreference) {
        guard let streamingQualitySetting else { return }
        streamingQualitySetting.setPreference(preference)
        streamingQuality = streamingQualitySetting.preference
    }

    /// Saves a download-quality choice. It applies to new downloads; songs already on the device
    /// stay as they are.
    public func setDownloadQuality(_ quality: DulcetDownloadQuality) {
        guard let downloadQualitySetting else { return }
        downloadQualitySetting.setQuality(quality)
        downloadQuality = downloadQualitySetting.quality
    }

    /// Saves the Dolby Atmos choice. It applies from the next song; what is playing goes on.
    public func setDolbyAtmos(_ mode: DulcetDolbyAtmosMode) {
        guard let dolbyAtmosSetting else { return }
        dolbyAtmosSetting.setMode(mode)
        dolbyAtmos = dolbyAtmosSetting.mode
    }

    /// Dolby Atmos on or off from Now Playing: the song that plays changes with it, in place.
    public func switchDolbyAtmos(on: Bool) {
        guard let dolbyAtmosSetting else { return }
        dolbyAtmosSetting.switchPlaying(on: on)
        dolbyAtmos = dolbyAtmosSetting.mode
    }

    /// Turns AutoPlay on or off. Off removes the tracks it queued; what is playing goes on.
    public func setAutoplay(_ enabled: Bool) {
        guard let listeningSetting, var preference = listening else { return }
        preference.autoplayEnabled = enabled
        listeningSetting.setListeningPreference(preference)
        listening = listeningSetting.listeningPreference
    }

    /// Chooses the crossfade length; 0 is off. It applies from the next boundary.
    public func setCrossfadeSeconds(_ seconds: Int) {
        guard let listeningSetting, let current = listening else { return }
        listeningSetting.setListeningPreference(
            DulcetListeningPreference(autoplayEnabled: current.autoplayEnabled, crossfadeSeconds: seconds, dj: current.dj)
        )
        listening = listeningSetting.listeningPreference
    }

    /// DJ mode on or off, and its dial. What is playing goes on.
    public func setDJ(_ dj: DulcetDJ) {
        guard let listeningSetting, var preference = listening else { return }
        preference.dj = dj
        listeningSetting.setListeningPreference(preference)
        listening = listeningSetting.listeningPreference
    }

    /// Sets the sleep timer, or cancels it with nil.
    public func setSleepTimer(_ choice: DulcetSleepTimerChoice?) {
        source.send(.setSleepTimer(choice))
    }

    func retryAccountRemoval() {
        guard snapshot.accountRemoval == .failed else { return }
        if (source as? any DulcetSavedServerManaging)?.retryFailedReplacement() != true { removeAccount() }
    }

    public func removeAccount() {
        // On the way to another server there is no sign-out to ask for: it would take the account in use.
        if let manager = source as? any DulcetSavedServerManaging, !manager.canSignOut, snapshot.accountRemoval != .failed { return }
        signOutOffer = nil
        signOutOfferSequence += 1
        let attempt = signOutOfferSequence
        let owner = signOutAccountID
        signOutOwner = owner
        guard let session = librarySession, session.reader != nil, session.account?.providerInstanceID == owner else {
            let pending = (source as? any DulcetSavedServerManaging)?.pendingAccountChangeCount()
            if pending == 0 {
                removeAccountNow()
            } else {
                offerSignOut(pending: pending, phase: .asking(online: false))
            }
            return
        }
        // Changes that have not reached the server are offered first: signing out discards them.
        let reader = session.readerGeneration
        session.pendingChangeCount { [weak self] pending in
            guard let self, self.signOutOfferSequence == attempt, self.signOutAccountID == owner,
                  session.readerGeneration == reader, session.account?.providerInstanceID == owner else { return }
            if pending.count == 0 {
                self.removeAccountNow()
            } else {
                self.offerSignOut(pending: pending.count, phase: .asking(online: session.isOnline))
            }
        }
    }

    private func removeAccountNow(discarding count: Int64? = 0) {
        guard signOutOwner == signOutAccountID else { return }
        guard let manager = source as? any DulcetSavedServerManaging else {
            queueFeeder.stop()
            source.send(.removeAccount)
            return
        }
        manager.signOut(discarding: count) { [weak self] pending in
            guard let self, self.signOutOwner == self.signOutAccountID else { return }
            self.offerSignOut(pending: pending, phase: .asking(online: self.librarySession?.isOnline == true))
        }
    }

    /// Keeps the account: the offer's default.
    public func dismissSignOutOffer() {
        signOutOfferSequence += 1
        signOutOffer = nil
    }

    /// Signs out, discarding the unsent changes the offer counted.
    public func signOutDiscardingChanges() {
        guard let offer = signOutOffer, offer.phase != .sending else { return }
        signOutOffer = nil
        removeAccountNow(discarding: offer.pendingCount)
    }

    /// Counts the demos begun here. The account page, which a sign-in opens on the iPhone, closes with it.
    var demosBegun = 0
    @ObservationIgnored private(set) var accountPagesClosed = 0

    /// Leaves the demo. A guest is asked nothing: what they changed there goes with the demo.
    func leaveDemo(opening form: DulcetAccountConnectRequest? = nil) {
        guard isDemoGuest else { return }
        dismissSignOutOffer()
        (source as? any DulcetSavedServerManaging)?.leaveDemo(opening: form)
    }

    /// Sends the unsent changes, then signs out once none are left. If the server cannot be
    /// reached the offer comes back saying so, and the account stays.
    public func sendChangesThenSignOut() {
        guard let session = librarySession, let offer = signOutOffer, offer.phase != .sending,
              signOutOwner == signOutAccountID, session.account?.providerInstanceID == signOutOwner else { return }
        offerSignOut(pending: offer.pendingCount, phase: .sending)
        let attempt = signOutOfferSequence
        let reader = session.readerGeneration
        session.submitPendingChanges { [weak self] reached in
            guard let self, self.signOutOffer?.id == attempt, self.signOutAccountID == self.signOutOwner,
                  session.readerGeneration == reader, session.account?.providerInstanceID == self.signOutOwner else { return }
            session.pendingChangeCount { [weak self] pending in
                guard let self, self.signOutOffer?.id == attempt, self.signOutAccountID == self.signOutOwner,
                      session.readerGeneration == reader, session.account?.providerInstanceID == self.signOutOwner else { return }
                if reached, pending.count == 0 {
                    self.signOutOffer = nil
                    self.removeAccountNow()
                } else {
                    self.offerSignOut(pending: pending.count, phase: reached ? .asking(online: true) : .sendFailed)
                }
            }
        }
    }

    private func offerSignOut(pending: Int64?, phase: DulcetSignOutOffer.Phase) {
        signOutOfferSequence += 1
        signOutOffer = DulcetSignOutOffer(id: signOutOfferSequence, pendingCount: pending, phase: phase)
    }

    public func dismissAccountRemovalFailure() {
        source.send(.dismissAccountRemovalFailure)
    }

    /// Re-reads the selected album's track list after a failure.
    public func retryAlbumTracks() {
        source.send(.retryAlbumTracks)
    }

    public func selectAlbum(_ id: DulcetProviderItemID) {
        source.send(.selectAlbum(id))
    }

    /// An explicit Siri/widget/CarPlay user action may reconnect even without a foreground scene.
    public func prepareForExternalPlayback() {
        (source as? any DulcetExternalPlaybackPreparing)?.prepareForExternalPlayback()
    }

    /// Bumped by every playback choice made through the store: playing something, a transport
    /// control, a jump or a clear. A request that started earlier (a station's first page) plays
    /// only if no choice came after it.
    public private(set) var playbackChoice = 0 {
        didSet {
#if os(iOS) || os(macOS)
            discoverSongsPlaying?.cancel()
            if serviceSongs?.looking != nil { serviceSongs?.looking = nil }
#endif
        }
    }
    /// Adds songs to a queue started from a whole list before it runs out.
    @ObservationIgnored let queueFeeder = DulcetQueueFeeder()

    @ObservationIgnored public var onPendingPlaybackChoice: (@MainActor () -> Void)?

    /// A playback choice whose songs are still loading.
    @discardableResult
    public func notePlaybackChoice() -> Int {
        playbackChoice += 1
        onPendingPlaybackChoice?()
        return playbackChoice
    }

    func beginReaderPlay() -> @MainActor () -> Bool {
        let choice = notePlaybackChoice()
        let session = librarySession
        let generation = session?.readerGeneration
        return { [weak self, weak session] in
            guard let self, let session else { return false }
            return playbackChoice == choice && librarySession === session && session.readerGeneration == generation
        }
    }

    public func playLibrary(shuffle: Bool) {
        queueFeeder.stop()
        notePlaybackChoice()
        dismissedPlaybackFailure = nil
        source.send(.playLibrary(shuffle: shuffle))
    }

    public func playAlbum(_ id: DulcetProviderItemID, shuffle: Bool) {
        queueFeeder.stop()
        notePlaybackChoice()
        dismissedPlaybackFailure = nil
        source.send(.playAlbum(id, shuffle: shuffle))
    }

    public func activateTrack(albumID: DulcetProviderItemID, trackID: DulcetProviderItemID) {
        queueFeeder.stop()
        notePlaybackChoice()
        dismissedPlaybackFailure = nil
        source.send(.activateTrack(albumID: albumID, trackID: trackID))
    }

    public func downloadTrack(_ id: DulcetProviderItemID) {
        source.send(.downloadTrack(id))
    }

    public func sendPlaybackControl(_ intent: DulcetPlaybackControlIntent) {
        switch intent {
        case .seek, .setShuffle, .cycleRepeat: break
        case .play, .pause, .toggle, .next, .previous, .retry: playbackChoice += 1
        }
        dismissedPlaybackFailure = nil
        source.send(.playbackControl(intent))
    }

    /// Whether the now-playing bar shows: something is queued, opening or failed -- and a
    /// failure has not been dismissed.
    public var showsNowPlayingBar: Bool {
        playbackFailed ? !playbackFailureDismissed : hasPlayer
    }

    /// Whether `target`'s music is what is sounding now, so its Play button shows Pause. Nil names no
    /// page (a source with no id), and nothing matches it.
    func playsTarget(_ target: DulcetPlayTarget?) -> Bool {
        guard let target else { return false }
        switch target {
        case .collection: return target == playingCollection
        case .song: return target == playingSong
        }
    }

    /// A Play button's press: pause when its own music is playing, and otherwise `start` -- which
    /// plays it from the top, in order, and leaves Shuffle off (the core's replacement does both).
    func pressPlay(_ target: DulcetPlayTarget?, start: () -> Void) {
        if playsTarget(target) {
            sendPlaybackControl(.pause)
        } else {
            start()
        }
    }

#if os(tvOS)
    /// The music of the control the remote rests on, while it rests on one that stands for some.
    struct MusicUnderRemote {
        let control: UUID
        let target: DulcetPlayTarget?
        let play: () -> Void
    }
    @ObservationIgnored var musicUnderRemote: MusicUnderRemote?

    /// The remote's Play: starts the music under the remote; when that is what plays already, or there is
    /// none, it pauses the song or goes on with it.
    func remotePlayPressed() {
        let player = snapshot.nowPlaying
        if let music = musicUnderRemote, !playerCoversPage, !matchesCurrent(music.target, in: player) {
            music.play()
        } else if let player {
            sendPlaybackControl(player.isPlaying ? .pause : .play)
        }
    }

    private func matchesCurrent(_ target: DulcetPlayTarget?, in player: DulcetNowPlaying?) -> Bool {
        guard let target, let player else { return false }
        switch target {
        case .collection: return target == player.sourceCollection
        case let .song(id): return player.current.id == id
        }
    }
#endif

    /// Whether this is the queue's current track, playing or paused. A listing marks its row by it.
    func isNowPlaying(_ track: DulcetTrack) -> Bool {
        nowPlayingTrackID == track.id
    }

    /// Which of a song's places in the music the queue came from is playing, counted from its first. Nil where
    /// the queue came from elsewhere, or has an order of its own.
    func playingOccurrence(of track: DulcetTrack, in target: DulcetPlayTarget) -> Int? {
        guard let player = snapshot.nowPlaying, player.sourceCollection == target, !player.shuffleEnabled,
              let index = player.currentEntryIndex, player.queueEntries.indices.contains(index) else { return nil }
        return player.queueEntries[..<index].filter { $0.track.id == track.id }.count
    }

    /// Puts the failed track's bar away. Nothing plays until the person starts something.
    public func dismissPlaybackFailure() {
        guard snapshot.playbackFailed else { return }
        dismissedPlaybackFailure = (snapshot.playbackFailure ?? .undescribed).identity
    }

    /// The library artist a credit leads to, or nil when there is no page to show.
    public func libraryArtistID(for credit: DulcetCredit) -> DulcetProviderItemID? {
        (source as? any DulcetLibraryNavigating)?.libraryArtistID(for: credit)
    }

    /// The library album a track belongs to, or nil when it cannot be identified.
    public func libraryAlbumID(for track: DulcetTrack) -> DulcetProviderItemID? {
        (source as? any DulcetLibraryNavigating)?.libraryAlbumID(for: track)
    }

    public func showAlbum(_ id: DulcetProviderItemID) {
        if readerOwnsLibrary {
            showReaderPage(.album(id))
            return
        }
        source.send(.showAlbum(id))
    }

    public func showArtist(_ id: DulcetProviderItemID) {
        if readerOwnsLibrary {
            showReaderPage(.artist(id))
            return
        }
        source.send(.showArtist(id))
    }

    // MARK: The reader's library

    /// The reader session the Library and Search surfaces read from, when there is one.
    public var librarySession: DulcetLibrarySession? {
        (source as? any DulcetLibrarySessionProviding)?.librarySession
    }

    /// Whether the reader draws Library and Search: an account is saved or connected.
    public var readerOwnsLibrary: Bool {
        guard let session = librarySession else { return false }
        return session.mode != .none
    }

    /// Nobody is signed in and nothing is saved: the Mac's window is the sign-in page alone, without a sidebar.
    var showsOnlySignIn: Bool {
        guard selectedDestination == .settings, !readerOwnsLibrary else { return false }
        switch snapshot.accountConnection { case .idle, .connecting, .failed: return true; case .saved, .connected: return false }
    }

    /// Opens a page from anywhere: from a destination with its own stack -- Library, and Search
    /// where it keeps pages -- it is pushed there; from elsewhere -- the player, Discover, a
    /// search result where Search keeps none -- Library comes forward showing it on top of the
    /// section it was left on.
    public func showReaderPage(_ route: DulcetReaderRoute) {
        let previousWriter = navigationWriter
        navigationWriter = "showReaderPage"
        defer { navigationWriter = previousWriter }
#if os(tvOS)
        if selectedDestination == .nowPlaying, !playerCoversPage {
            selectDestination(.library)
            pagesUnderPlayer = readerPath.count
        }
#endif
        if sidebarListsLibrary, selectedDestination == .nowPlaying { leavePlayer() }
        readerReturn = nil
        readerArrival = route
#if !os(tvOS)
        if route == .wishlist, sidebarListsLibrary {
            openLibraryRow(.wishlist, atFirstPage: true)
            return
        }
        if route == .wishlist {
            if selectedDestination != .library { selectDestination(.library) }
            readerPath = [.wishlist]
            return
        }
#endif
        if isReaderDestination {
            if readerPath.last != route || readerPath.count == pagesUnderPlayer { readerPath.append(route) }
        } else {
            selectDestination(.library)
            readerPath = readerPath.prefix(firstPageCount) + [route]
        }
    }

#if os(macOS)
    /// Music's Go to Current Song: the playlist the song is playing from, or else its album, with the
    /// song selected and in view. A song played from Songs stays there while Songs shows it. Now
    /// Playing when none of them can be opened.
    func showPlayingSong() {
        guard let playing = snapshot.nowPlaying else { return }
        if playing.source?.kind == .library, songSelection.tableHolds?(playing.current.id) == true {
            songSelection.reveal(playing)
            return
        }
        let route: DulcetReaderRoute
        if let source = playing.source, source.kind == .playlist, let playlist = source.id {
            route = .playlist(playlist)
        } else if let album = libraryAlbumID(for: playing.current) {
            route = .album(album)
        } else {
            selectDestination(.nowPlaying)
            return
        }
        if !isReaderDestination || readerPath.last != route { showReaderPage(route) }
        songSelection.reveal(playing)
    }
#endif

#if os(macOS)
    /// Where the column with the pages is in the window.
    var pageColumn: CGRect = .zero
#endif

    /// Pushes a page on top of the showing destination's stack.
    public func pushReaderPage(_ route: DulcetReaderRoute) { pushReaderPage(route, from: nil) }

    /// The tile the last page opened from, and that page: it grows out of the tile and closes into it.
    @ObservationIgnored private(set) var zoomOrigin: (route: DulcetReaderRoute, tile: UUID)?

    /// The page just opened grows out of `tile`, for a tile that leaves the opening to its page.
    func lastPageGrows(from tile: UUID) {
        zoomOrigin = isReaderDestination ? readerPath.last.map { ($0, tile) } : nil
    }

    /// The tile each page was opened from, for the remote on the way back.
    @ObservationIgnored private var tilesPressed: [DulcetReaderRoute: UUID] = [:]

    func pushReaderPage(_ route: DulcetReaderRoute, from tile: UUID?) {
        zoomOrigin = isReaderDestination ? tile.map { (route, $0) } : nil
        tilesPressed[route] = tile
        let previousWriter = navigationWriter
        navigationWriter = "pushReaderPage"
        defer { navigationWriter = previousWriter }
        guard isReaderDestination else {
            showReaderPage(route)
            return
        }
        readerReturn = nil
        readerArrival = route
        readerPath.append(route)
    }

    /// Native value links append one route; Back writes a prefix. Both update the same
    /// stored path so a publication or tab return cannot discard a displayed native push.
    func receiveReaderPathFromStack(to path: [DulcetReaderRoute], presentedRoutes: Set<DulcetReaderRoute>? = nil) {
        if path.count == readerPath.count + 1,
           Array(path.dropLast()) == readerPath, let route = path.last {
            pushReaderPage(route)
            return
        }
        if let presentedRoutes {
            popReaderFromStack(to: path, presentedRoutes: presentedRoutes)
        } else {
            // The TV stack preserves its native Back behavior without a delayed presentation cache.
            popReader(to: path)
        }
    }

    /// A stack can report its initial empty path before it has displayed a pushed page.
    /// The binding supplies the routes that this particular stack has actually presented.
    func popReaderFromStack(to path: [DulcetReaderRoute], presentedRoutes: Set<DulcetReaderRoute>) {
        guard readerPath.last.map(presentedRoutes.contains) ?? true else {
            navigationBindingReceipt("popReaderFromStack", oldPath: String(describing: readerPath),
                                     newPath: String(describing: path), outcome: "guard-dropped:unpresented-route")
            return
        }
        popReader(to: path)
    }

    /// The back button or the edge swipe left the stack at `path`, a prefix of the one it held.
    public func popReader(to path: [DulcetReaderRoute]) {
        let previousWriter = navigationWriter
        navigationWriter = "popReader"
        defer { navigationWriter = previousWriter }
        guard path.count < readerPath.count,
              Array(readerPath.prefix(path.count)) == path else { return }
        if path.count < firstPageCount {
            // What the row opened is gone, a playlist deleted from its own page.
            openLibraryRow(.myLibrarySection(.playlists), atFirstPage: true)
            return
        }
        let opened = readerPath[path.count]
        readerReturn = DulcetReaderReturn(page: path.last, opened: opened, tile: tilesPressed[opened])
        readerArrival = nil
        readerPath = path
        if path.count == pagesUnderPlayer {
            readerReturn = nil
            selectDestination(.nowPlaying)
            pagesUnderPlayer = nil
        }
    }

    /// Where Back last landed and what it came back from: the page now on top (nil for the
    /// section at the root) and the route that page had opened. On a remote, focus goes back to
    /// the item that opened the page left, as in the platform's own Music app; the focus engine
    /// alone puts it on the first control of the page, the Library's section bar. Cleared when
    /// that item takes focus, and by any push or section change.
    public private(set) var readerReturn: DulcetReaderReturn?

    /// The item Back returned to holds focus again.
    public func readerReturnFocused() {
        readerReturn = nil
    }

    /// The page just opened, until one of its controls takes focus. On a remote nothing else
    /// puts focus on a page whose content arrives after it is pushed: the focus engine finds no
    /// control on it yet and falls back to the app's section bar, where Back leaves the app.
    /// Cleared when the page's first control takes focus, and by Back or a section change.
    public private(set) var readerArrival: DulcetReaderRoute?

    /// A control of the page just opened holds focus.
    public func readerArrivalFocused() {
        readerArrival = nil
    }

    /// Whether Back has a page to leave: a destination with its own stack is showing and a page
    /// is pushed on it, or the player covers the place it was opened from.
    public var canGoBackInLibrary: Bool {
        playerCoversPlace || (isReaderDestination && readerOwnsLibrary && readerPath.count > firstPageCount)
    }

    /// Whether Back leaves the player, which has no sidebar row of its own to leave it by.
    var playerCoversPlace: Bool { sidebarListsLibrary && selectedDestination == .nowPlaying }

    /// Back from the keyboard or the menu bar: the same one step the back button takes.
    public func goBackInLibrary() {
        guard canGoBackInLibrary else { return }
        if playerCoversPlace {
            leavePlayer()
            return
        }
        popReader(to: Array(readerPath.dropLast()))
    }

    /// Tells whoever listens to a station without a streaming service what one would bring.
    let serviceHint = DulcetServiceHint()

    /// The playing track as a favourite: offered only while the reader holds the account the
    /// track came from, with what the person currently sees on its heart.
    public var playingTrackFavourite: (target: DulcetFavouriteTarget, isFavourite: Bool)? {
        guard let session = librarySession,
              let track = snapshot.nowPlaying?.current,
              let favourite = nowPlayingFavourite(for: track) else { return nil }
        return (favourite.target, session.isFavourite(favourite.target, published: favourite.published))
    }

    /// The heart Now Playing draws for `track`, on every Apple platform: offered only while the
    /// reader holds the account the track came from (§16.20). `published` is what the session last
    /// saw published for it, else the queue's own copy -- which is as old as the queue. The button
    /// goes through the session like every other heart, so pending, held and saved are the same.
    public func nowPlayingFavourite(
        for track: DulcetTrack
    ) -> (target: DulcetFavouriteTarget, published: Bool?)? {
        guard track.streamed == nil, let session = librarySession, session.reader != nil,
              track.id.providerInstanceID == session.account?.providerInstanceID else { return nil }
        return (
            DulcetFavouriteTarget(kind: .track, id: track.id),
            session.knownFavourites[DulcetFavouriteKey(kind: .track, id: track.id)] ?? track.isFavorite
        )
    }

    /// Flips the playing track's heart, from the lock screen, the menu bar or a shortcut.
    @discardableResult
    public func togglePlayingTrackFavourite() -> Bool {
        guard let session = librarySession, let (target, isFavourite) = playingTrackFavourite else {
            return false
        }
        return session.setFavourite(target, favourite: !isFavourite)
    }

    /// A sidebar or TV-bar section: Library, at that section's root.
    public func selectLibrarySection(_ section: DulcetLibrarySection) {
        let previousWriter = navigationWriter
        navigationWriter = "selectLibrarySection"
        defer { navigationWriter = previousWriter }
        if sidebarListsLibrary, let row = libraryRow(for: section) {
            librarySection = section
            openLibraryRow(row, atFirstPage: true)
            return
        }
        let destination: DulcetSidebarDestination = (section == .favourites || section == .playlists) ? .library : .browse
        if selectedDestination != destination {
            selectDestination(destination)
        }
        librarySection = section
        readerPath = section == .home ? [] : [.section(section)]
        readerReturn = nil
        readerArrival = nil
    }

    /// The sidebar row for a section. Albums, artists and genres are the server's where the person has a
    /// library of their own beside it.
    private func libraryRow(for section: DulcetLibrarySection) -> DulcetReaderRoute? {
        switch section {
        case .home: nil
        case .albums: myLibraryAvailable ? .serverSection(.albums) : .myLibrarySection(.albums)
        case .artists: myLibraryAvailable ? .serverSection(.artists) : .myLibrarySection(.artists)
        case .genres: .section(.genres)
        case .playlists: .myLibrarySection(.playlists)
        case .favourites: .section(.favourites)
        }
    }

    /// Plays tracks a reader screen resolved.
    public func playTracks(_ intent: DulcetPlaybackQueueIntent) {
        queueFeeder.stop()
        notePlaybackChoice()
        dismissedPlaybackFailure = nil
        source.send(.playTracks(intent))
    }

    func currentQueueCheck() -> @MainActor () -> Bool {
        let queue = (source as? any DulcetQueueIdentifying)?.queueGeneration
        let session = librarySession
        let reader = session?.readerGeneration
        return { [weak self, weak session] in
            guard let self, let session else { return false }
            return librarySession === session && session.readerGeneration == reader
                && (source as? any DulcetQueueIdentifying)?.queueGeneration == queue
        }
    }

    /// Whether the playback controller can edit the live queue. Play Next and Add to Queue are
    /// offered only then -- hidden, never shown disabled.
    public var queueEditingEnabled: Bool {
        (source as? any DulcetLibraryNavigating)?.queueEditingEnabled == true
    }

    /// ⌘F: on the Mac the page's own find field, where it has one. Otherwise go to Search, and ask
    /// its field for focus.
    public func focusSearch() {
#if os(macOS)
        if let findInPage, selectedDestination != .nowPlaying {
            findInPage.focus()
            return
        }
#endif
        if selectedDestination != .search {
            selectDestination(.search)
        }
        // The field belongs to Search's root: come back out of any page opened from a result.
        if searchKeepsPages, !readerPath.isEmpty {
            popReader(to: [])
        }
        askForSearchFocus()
    }

    func askForSearchFocus() { searchFocusRequested = true }

    /// Search was pressed: the words are what the person wanted to say.
    func finishTypingSearch() {
        searchedWords = searchQuery
        librarySession?.rememberSearch(searchQuery)
    }

    /// Ask the search field to give up the keyboard: a result was used.
    func dismissSearchKeyboard() {
        searchKeyboardDismissals += 1
#if os(iOS)
        // The focus state the shell and the page hold is the first way down. It reaches a field
        // only while the view that owns it is the one SwiftUI updates; the use test found the
        // keyboard still up over the mini player after a search result played offline (ASSUMED
        // cause: that update was skipped), so the responder chain is asked as well.
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
#endif
    }

    /// The search field took the focus a search command asked for.
    public func searchFocusRequestHandled() {
        searchFocusRequested = false
    }

    /// Play Next, Play Later, reorder, remove, clear upcoming, and jump to a queue row.
    public func editQueue(_ intent: DulcetQueueEditIntent) {
        switch intent {
        case .move, .moveEntries, .removeEntries, .goOn, .place, .renewStation: break
        case .playNext, .playLater:
            if !hasPlayer && snapshot.playbackFailure?.queueEntryID == nil { playbackChoice += 1 }
        case .clearUpcoming, .jump: playbackChoice += 1
        }
        if intent == .clearUpcoming { queueFeeder.stop() }
        if case .jump = intent { lastEditWasJump = true } else { lastEditWasJump = false }
        source.send(.editQueue(intent))
    }

    /// What a refused edit is told as: a song of Up Next that isn't here says why, the list itself hasn't changed.
    @ObservationIgnored private var lastEditWasJump = false
    public var refusedEditWords: String { lastEditWasJump ? DulcetStrings.readerPlaysOnReconnect : DulcetStrings.queueEditRefused }

    /// A queue edit that failed before it could be asked for, such as a drop that carries
    /// nothing. It gets the same feedback as an edit the queue refused.
    public func reportRefusedQueueEdit() {
        source.send(.reportRefusedQueueEdit)
    }

    public func loadMoreSearchResults(_ kind: DulcetSearchResultKind) {
        source.send(.loadMoreSearchResults(kind))
    }

    public func retrySearch() {
        source.send(.retrySearch)
    }

    public func activateSearchResult(_ id: DulcetProviderItemID) {
        queueFeeder.stop()
        dismissedPlaybackFailure = nil
        source.send(.activateSearchResult(id))
    }

    public func cachedArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        allowingOtherSizes: Bool = true
    ) -> CGImage? {
        (source as? any DulcetArtworkLoading)?.cachedArtwork(
            reference, sizeBucket: sizeBucket, allowingOtherSizes: allowingOtherSizes)
    }

    func artworkData(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket) -> (key: DulcetArtworkCacheKey, data: Data)? {
        (source as? any DulcetArtworkLoading)?.artworkData(reference, sizeBucket: sizeBucket)
    }

    func bringArtwork(_ pictures: [DulcetReadPicture]) {
        (source as? any DulcetArtworkLoading)?.bringArtwork(pictures)
    }

    func bringStoredArtwork(_ pictures: [(reference: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket)], within limit: Duration) {
        (source as? any DulcetArtworkLoading)?.bringStoredArtwork(pictures, within: limit)
    }

    func isMadeCover(_ reference: DulcetArtworkReference) -> Bool {
        (source as? any DulcetArtworkLoading)?.isMadeCover(reference) ?? false
    }

    /// The decoded picture a ``loadArtwork(_:sizeBucket:completion:)`` outcome left in the
    /// memory cache: the requested size, or the other size the device cache answered with.
    func cachedArtwork(
        _ reference: DulcetArtworkReference,
        loadedAs outcome: DulcetArtworkFetchOutcome,
        requested: DulcetArtworkSizeBucket
    ) -> CGImage? {
        let bucket = if case let .loadedFromOtherSize(_, actual) = outcome { actual } else { requested }
        return cachedArtwork(reference, sizeBucket: bucket, allowingOtherSizes: false)
    }

    @discardableResult
    public func loadArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        guard let loader = source as? any DulcetArtworkLoading else {
            completion(.unavailable)
            return nil
        }
        return loader.loadArtwork(reference, sizeBucket: sizeBucket, completion: completion)
    }

    func loadPhoto(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        guard let loader = source as? any DulcetArtworkLoading else {
            completion(.unavailable)
            return nil
        }
        return loader.loadPhoto(reference, sizeBucket: sizeBucket, completion: completion)
    }

    private func receive(_ snapshot: DulcetSnapshot) {
        if snapshot.accountRemoval == .removing, storedSnapshot.accountRemoval != .removing,
           (source as? DulcetAccountDataSource)?.removingActiveAccount == true {
            queueFeeder.pause()
        }
        if signOutOffer != nil, signOutOwner != signOutAccountID { dismissSignOutOffer() }
        if Self.isPlaybackTick(snapshot, after: storedSnapshot) {
            withMutation(keyPath: \.playbackElapsed) { storedSnapshot = snapshot }
            return
        }
        let previousWriter = navigationWriter
        navigationWriter = "receive"
        defer { navigationWriter = previousWriter }
        isApplyingSourceSnapshot = true
        followLibraryPage(in: snapshot, arrivingFrom: self.snapshot.selectedDestination)
        if !snapshot.playbackFailed { dismissedPlaybackFailure = nil }
        if playingSong != snapshot.nowPlaying?.playingSong { playingSong = snapshot.nowPlaying?.playingSong }
        if playingCollection != snapshot.nowPlaying?.playingCollection { playingCollection = snapshot.nowPlaying?.playingCollection }
        if accountConnected != snapshot.accountConnected { accountConnected = snapshot.accountConnected }
        let connecting = snapshot.accountConnection == .connecting
        if accountIsConnecting != connecting { accountIsConnecting = connecting }
        if accountFailed != snapshot.accountFailed { accountFailed = snapshot.accountFailed }
        if hasPlayer != snapshot.hasPlayer { hasPlayer = snapshot.hasPlayer }
        if playbackFailed != snapshot.playbackFailed { playbackFailed = snapshot.playbackFailed }
        let movesCurrentTrack = snapshot.nowPlaying?.current.id != storedSnapshot.nowPlaying?.current.id
        withMutation(keyPath: \.snapshot) {
            withMutation(keyPath: \.playbackElapsed) {
                if movesCurrentTrack {
                    withMutation(keyPath: \.nowPlayingTrackID) { storedSnapshot = snapshot }
                } else {
                    storedSnapshot = snapshot
                }
            }
        }
        var destination = requestedBrowse && snapshot.selectedDestination == .library
            ? .browse : snapshot.selectedDestination
#if os(macOS)
        // Settings has the form for another sign-in. The window stays on its page.
        if destination == .settings, readerOwnsLibrary, (source as? DulcetAccountDataSource)?.hasAccountBehindForm == true {
            destination = selectedDestination
        }
#endif
        if destination != selectedDestination {
            // A destination change the source makes on its own -- playback moving the app to Now
            // Playing -- saves and restores the reader's stacks exactly as a choice on the bar
            // does, or Library loses the page it was left on.
            leavePlace(for: destination)
        }
        selectedDestination = destination
        searchQuery = snapshot.searchQuery
        accountServerURL = snapshot.accountForm.serverURL
        accountUsername = snapshot.accountForm.username
        accountPassword = snapshot.accountForm.password
        accountAllowLocalHTTP = snapshot.accountForm.allowLocalHTTP
        isApplyingSourceSnapshot = false
        feedQueue()
    }

    /// Goes on with the list a queue came from, also after a restart; `defaults` keeps where it is.
    public func keepQueueGoing(in defaults: UserDefaults) {
        queueFeeder.remember(in: defaults)
        feedQueue()
    }

    private func feedQueue() {
        guard queueFeeder.isFed, let session = librarySession,
              (source as? DulcetAccountDataSource)?.removingActiveAccount != true else { return }
        if session.account?.providerInstanceID != queueFeeder.provider {
            queueFeeder.pause()
            return
        }
        let playing = storedSnapshot.nowPlaying
        let entries = playing?.queueEntries ?? []
        let index = playing?.currentEntryIndex.flatMap { entries.indices.contains($0) ? $0 : nil }
        queueFeeder.queueChanged(DulcetQueueFeeder.Queue(
            songs: index == nil ? [] : entries.filter { !$0.isAutoplay }.map(\.track.id),
            playing: index.map { entries[...$0].filter { !$0.isAutoplay }.count - 1 } ?? 0,
            repeatsAll: playing?.repeatMode == .all,
            stopsAtEnd: playing?.sleepTimer?.choice == .endOfQueue
        ), in: session) { [weak self] tracks, name in
            (self?.source as? DulcetAccountDataSource)?.continueQueue(.goOn(
                DulcetQueueAddition(tracks: tracks, sourceKind: .library, sourceID: nil, sourceDisplayName: name),
                keepingHeard: DulcetQueueFeeder.keptHeard
            )) == true
        }
    }

    /// Whether `next` differs from `previous` only in the playing track's elapsed time. An
    /// identical publication is not a tick: a source republishes unchanged to say that
    /// something read beside the snapshot (saved servers, say) has changed.
    static func isPlaybackTick(_ next: DulcetSnapshot, after previous: DulcetSnapshot) -> Bool {
        guard let elapsed = previous.nowPlaying?.elapsed, next.nowPlaying != nil,
              next.nowPlaying?.elapsed != elapsed else { return false }
        var aligned = next
        aligned.nowPlaying?.elapsed = elapsed
        return aligned == previous
    }

    /// Keeps the library stack in step with the page the source is showing. A page already in the
    /// stack is the one being returned to, so everything above it is popped; a page arriving from
    /// another destination -- an album opened from a search result or from the player -- starts
    /// the stack afresh on the grid; any other page is pushed. A library surface with no page on
    /// it is the grid, and empties the stack, except while a read is still loading: that read is
    /// the answer to the page that was asked for.
    private func followLibraryPage(
        in snapshot: DulcetSnapshot,
        arrivingFrom previousDestination: DulcetSidebarDestination
    ) {
        guard snapshot.selectedDestination == .library,
              snapshot.state != .libraryLoading else { return }
        guard let page = DulcetLibraryRoute.page(in: snapshot) else {
            libraryPath = []
            return
        }
        if let index = libraryPath.lastIndex(of: page) {
            libraryPath = Array(libraryPath[...index])
        } else if previousDestination != .library {
            libraryPath = [page]
        } else {
            libraryPath.append(page)
        }
    }
}

private extension DulcetSnapshot {
    /// Something is queued or opening.
    var hasPlayer: Bool { nowPlaying != nil || playbackStatus == .preparing }
    var accountFailed: Bool { if case .failed = accountConnection { true } else { false } }
}
