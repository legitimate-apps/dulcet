import Foundation
import SwiftUI

#if os(macOS) || os(iOS)
extension DulcetPresentationStore {
    /// The sidebar row that is lit. The player covers the place it was opened from, whose row stays lit.
    var sidebarRow: DulcetMacSidebarRow? {
        guard let place = selectedDestination == .nowPlaying ? placeBehindPlayer : selectedDestination else { return nil }
        guard place == .library, let row = libraryRow else { return .destination(place) }
        // A playlist made here opens under a local id until the server has given it one.
        if case let .playlist(id) = row, let playlists = librarySession?.playlists {
            return .page(.playlist(.init(providerInstanceID: id.providerInstanceID, rawID: playlists.resolvedID(id.rawID))))
        }
        return .page(row)
    }

    /// A row was clicked, reached with the arrow keys or chosen in the menu bar.
    func chooseSidebarRow(_ row: DulcetMacSidebarRow) {
#if os(macOS)
        // Chosen before the library is there, it is what opens then, not the row of the last launch.
        if readerOwnsLibrary { hasRestoredSidebar = true } else if !hasRestoredSidebar { sidebarMemory?.remember(row) }
#endif
        if selectedDestination == .nowPlaying, row == sidebarRow {
            leavePlayer()
            return
        }
        switch row {
        case let .destination(destination): navigate(to: destination)
        case let .page(route): openLibraryRow(route)
        }
    }

    /// The lit playlist was deleted, here or somewhere else: the page that listed it takes its place.
    func leaveDeletedPlaylist(before: [DulcetReaderRoute: DulcetReaderRoute], now: [DulcetReaderRoute: DulcetReaderRoute]) {
        guard case let .page(row) = sidebarRow, let page = before[row], now[row] == nil else { return }
        openLibraryRow(page, atFirstPage: true)
    }
}
#endif

#if os(macOS)
/// What the window comes back to at the next launch.
extension DulcetPresentationStore {
    /// Opens the row the window was left on, once, when the library it belongs to is there.
    func restoreSidebarRow() {
        guard !hasRestoredSidebar, readerOwnsLibrary, let sidebarMemory else { return }
        hasRestoredSidebar = true
        if let row = sidebarMemory.row(account: librarySession?.account?.providerInstanceID) { chooseSidebarRow(row) }
    }

    func rememberSidebarRow(_ row: DulcetMacSidebarRow?) {
        // Before the restore, the lit row is only where every launch starts.
        guard hasRestoredSidebar, let row else { return }
        sidebarMemory?.remember(row)
    }
}

/// The sidebar's lit row, kept on this Mac between launches.
@MainActor
public final class DulcetMacSidebarMemory {
    private let defaults: UserDefaults
    private static let rowKey = "dulcet.mac.sidebar.row"
    private static let panelKey = "dulcet.mac.panel"
    private static let artistKey = "dulcet.mac.artist"

    public init(defaults: UserDefaults = .standard) { self.defaults = defaults }

    /// The artist chosen on the Artists page. Its id means something only on its own account.
    var artist: DulcetProviderItemID? {
        get {
            guard let saved = defaults.stringArray(forKey: Self.artistKey), saved.count == 2 else { return nil }
            return DulcetProviderItemID(providerInstanceID: saved[1], rawID: saved[0])
        }
        set { defaults.set(newValue.map { [$0.rawID, $0.providerInstanceID] }, forKey: Self.artistKey) }
    }

    /// Lyrics or Up Next, if one was open beside the page.
    var sidePanel: DulcetMacSidePanel? {
        get { defaults.string(forKey: Self.panelKey).flatMap(DulcetMacSidePanel.init) }
        set { defaults.set(newValue?.rawValue, forKey: Self.panelKey) }
    }

    /// The kind of row, what it names, and for a playlist or pinned item the account it belongs to.
    func remember(_ row: DulcetMacSidebarRow) {
        let saved: [String]? = switch row {
        case let .destination(destination):
            // An account being connected is not a place to come back to.
            destination == .settings ? nil : ["place", destination.rawValue]
        case let .page(route):
            switch route {
            case let .myLibrarySection(section): ["library", section.rawValue]
            case let .serverSection(section): ["server", section.rawValue]
            case let .section(section): ["section", section.rawValue]
            case .downloaded: ["downloaded"]
            case .wishlist: ["wishlist"]
            case let .playlist(id): ["playlist", id.rawID, id.providerInstanceID]
            case let .playlistFolder(id): ["playlistFolder", id.rawID, id.providerInstanceID]
            case let .album(id): ["album", id.rawID, id.providerInstanceID]
            case let .artist(id): ["artist", id.rawID, id.providerInstanceID]
            default: nil
            }
        }
        if let saved { defaults.set(saved, forKey: Self.rowKey) }
    }

    /// The saved row, unless it belongs to an account other than `account`.
    func row(account: String?) -> DulcetMacSidebarRow? {
        guard let saved = defaults.stringArray(forKey: Self.rowKey), let kind = saved.first else { return nil }
        let name = saved.dropFirst().first ?? ""
        let id: DulcetProviderItemID? = saved.count == 3 && saved[2] == account
            ? DulcetProviderItemID(providerInstanceID: saved[2], rawID: name) : nil
        switch kind {
        case "place": return DulcetSidebarDestination(rawValue: name).map(DulcetMacSidebarRow.destination)
        case "library": return DulcetMyLibrarySection(rawValue: name).map { .page(.myLibrarySection($0)) }
        case "server": return DulcetMyLibrarySection(rawValue: name).map { .page(.serverSection($0)) }
        case "section": return DulcetLibrarySection(rawValue: name).map { .page(.section($0)) }
        case "downloaded": return .page(.downloaded)
        case "wishlist": return .page(.wishlist)
        case "playlist": return id.map { .page(.playlist($0)) }
        case "playlistFolder": return id.map { .page(.playlistFolder($0)) }
        case "album": return id.map { .page(.album($0)) }
        case "artist": return id.map { .page(.artist($0)) }
        default: return nil
        }
    }
}

/// Close and Mini Player on the player, where Music has them. It covers the whole window, and Escape closes it too.
struct DulcetMacPlayerWindowButtons: ViewModifier {
    @Environment(\.openWindow) private var openWindow
    let store: DulcetPresentationStore
    let isShown: Bool

    func body(content: Content) -> some View {
        content.toolbar {
            if isShown, store.playerCoversPlace {
                ToolbarItemGroup(placement: .navigation) {
                    Button { store.goBackInLibrary() } label: { mark(DulcetStrings.close, "xmark") }
                        .keyboardShortcut(.cancelAction)
                        .help(DulcetStrings.close)
                        .accessibilityIdentifier("dulcet.player.close")
                    if isOnBackdrop {
                        Button {
                            openWindow(id: DulcetMacMiniPlayer.windowID)
                            DulcetMacMainWindow.shared.putAway()
                        } label: { mark(DulcetStrings.miniPlayerSwitch, "pip.enter") }
                            .help(DulcetStrings.miniPlayerSwitch)
                            .accessibilityIdentifier("dulcet.player.miniPlayer")
                    }
                }
            }
        }
    }

    /// The cover's dark colours are behind the toolbar; a song that loads or failed stands on the plain window.
    private var isOnBackdrop: Bool {
        store.snapshot.nowPlaying != nil && store.snapshot.state != .nowPlayingPreparing && store.snapshot.state != .nowPlayingFailed
    }

    private func mark(_ title: String, _ symbol: String) -> some View {
        Label(title, systemImage: symbol)
            .dulcetForeground(.primaryTextOnWindow)
            .transformEnvironment(\.colorScheme) { if isOnBackdrop { $0 = .dark } }
    }
}
#endif
