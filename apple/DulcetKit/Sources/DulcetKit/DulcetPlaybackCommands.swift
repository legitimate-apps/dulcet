#if os(macOS) || os(iOS)
import SwiftUI

public enum DulcetPlaybackMenuCommand: Sendable, Hashable {
    case playPause
    case next
    case previous
    case toggleShuffle
    case cycleRepeat
    case seekForward
    case seekBackward
}

public struct DulcetPlaybackMenuState: Sendable, Hashable {
    public static let seekInterval: Duration = .seconds(15)

    public let nowPlaying: DulcetNowPlaying?

    public init(nowPlaying: DulcetNowPlaying?) {
        self.nowPlaying = nowPlaying
    }

    public func isEnabled(_ command: DulcetPlaybackMenuCommand) -> Bool {
        guard let nowPlaying else { return false }
        switch command {
        case .next:
            return nowPlaying.canGoNext
        case .previous:
            return nowPlaying.canGoPrevious
        case .seekForward, .seekBackward:
            return nowPlaying.seekability == .seekable && nowPlaying.duration != nil
        case .playPause, .toggleShuffle, .cycleRepeat:
            return true
        }
    }

    public func action(
        for command: DulcetPlaybackMenuCommand
    ) -> DulcetPlaybackControlIntent? {
        guard isEnabled(command), let nowPlaying else { return nil }
        switch command {
        case .playPause:
            return nowPlaying.isPlaying ? .pause : .play
        case .next:
            return .next
        case .previous:
            return .previous
        case .toggleShuffle:
            return .setShuffle(!nowPlaying.shuffleEnabled)
        case .cycleRepeat:
            return .cycleRepeat
        case .seekForward:
            return .seek(min(
                nowPlaying.duration ?? nowPlaying.elapsed,
                nowPlaying.elapsed + Self.seekInterval
            ))
        case .seekBackward:
            return .seek(max(.zero, nowPlaying.elapsed - Self.seekInterval))
        }
    }
}

public struct DulcetPlaybackCommands: Commands {
    private let store: DulcetPresentationStore

    public init(store: DulcetPresentationStore) {
        self.store = store
    }

    public var body: some Commands {
        // The items are a view, so SwiftUI reads their titles and enabled states again whenever the
        // store they use changes.
        CommandMenu(DulcetStrings.playbackMenu) {
            DulcetPlaybackMenuItems(store: store)
        }

#if os(macOS)
        CommandMenu(DulcetStrings.menuSong) {
            DulcetSongMenuItems(store: store)
        }
#endif

        CommandGroup(after: .textEditing) {
            DulcetFindMenuItem(store: store)
        }

#if os(macOS)
        // The system's own item opens a help book, and there is none.
        CommandGroup(replacing: .help) {
            Link(DulcetStrings.menuHelp, destination: DulcetLinks.support)
                .keyboardShortcut("?", modifiers: .command)
        }
#endif
    }
}

#if os(macOS)
/// Everything the selected songs' own context menu holds. With none selected, what it would mostly hold, dimmed.
private struct DulcetSongMenuItems: View {
    let store: DulcetPresentationStore

    /// The menu bar keeps the items it has made; these make it ask for them again.
    private struct Shown: Hashable {
        let song: DulcetProviderItemID
        var others: Set<DulcetMacSongSelection.Row> = []
        var inQueue: [DulcetQueueEntryID] = []
        let isFavorite: Bool?
        let downloads: Int
    }

    var body: some View {
        if let queue = store.songSelection.inQueue {
            queue.menu()
                .id(Shown(song: queue.song, inQueue: queue.rows, isFavorite: store.librarySession?.isFavourite(queue.song, published: nil),
                          downloads: store.downloadStateRevision))
                .environment(store)
                .environment(\.dulcetSongShareHost, store.songSelection.shareHost)
        } else if let row = store.songSelection.selected, let menu = store.songSelection.menu {
            menu()
                .id(Shown(song: row.song, others: store.songSelection.others, isFavorite: store.librarySession?.isFavourite(row.song, published: nil),
                          downloads: store.downloadStateRevision))
                .environment(store)
                .environment(\.dulcetSongShareHost, store.songSelection.shareHost)
        } else {
            Group {
                Section {
                    Button(DulcetStrings.play, systemImage: "play") {}
                    Button(DulcetStrings.playNext, systemImage: "text.line.first.and.arrowtriangle.forward") {}
                    Button(DulcetStrings.addToQueue, systemImage: "text.line.last.and.arrowtriangle.forward") {}
                }
                Section {
                    Button(DulcetStrings.goToAlbum, systemImage: "square.stack") {}
                    Button(DulcetStrings.goToArtist, systemImage: "music.mic") {}
                }
                Section {
                    Button(DulcetStrings.playlistAddToEllipsis, systemImage: "text.badge.plus") {}
                    if store.canDownload { Button(DulcetStrings.download, systemImage: "arrow.down.circle") {} }
                    Button(DulcetStrings.shareSong, systemImage: "square.and.arrow.up") {}
                }
                Section {
                    Button(DulcetStrings.getInfo, systemImage: "info.circle") {}
                }
            }
            .disabled(true)
        }
    }
}
#endif

/// Command-F finds in the page where it has a field for that, and otherwise goes to Search.
private struct DulcetFindMenuItem: View {
    let store: DulcetPresentationStore

    var body: some View {
        Button(title) { store.focusSearch() }
            .keyboardShortcut("f", modifiers: [.command])
            .disabled(store.showsOnlySignIn)
    }

    private var title: String {
#if os(macOS)
        if store.selectedDestination != .nowPlaying, let find = store.findInPage { return find.title }
#endif
        return DulcetStrings.menuSearch
    }
}

private struct DulcetPlaybackMenuItems: View {
    let store: DulcetPresentationStore

    var body: some View {
        Button(playPauseTitle) {
            if state.isEnabled(.playPause) { perform(.playPause) } else { playSelected() }
        }
        .keyboardShortcut(.space, modifiers: [])
        .disabled(!state.isEnabled(.playPause) && !canPlaySelected)

        Divider()

        // Command-arrow, as the system's own music player uses. A bare arrow key belongs to
        // whatever list or text field has focus.
        Button(DulcetStrings.next) {
            perform(.next)
        }
        .keyboardShortcut(.rightArrow, modifiers: [.command])
        .disabled(!state.isEnabled(.next))

        Button(DulcetStrings.previous) {
            perform(.previous)
        }
        .keyboardShortcut(.leftArrow, modifiers: [.command])
        .disabled(!state.isEnabled(.previous))

#if os(macOS)
        Button(DulcetStrings.menuGoToCurrentSong) {
            store.showPlayingSong()
        }
        .keyboardShortcut("l", modifiers: [.command])
        .disabled(store.nowPlayingTrackID == nil)
#endif

        Divider()

        Button(shuffleTitle) {
            perform(.toggleShuffle)
        }
        .disabled(!state.isEnabled(.toggleShuffle))

        Button(repeatTitle) {
            perform(.cycleRepeat)
        }
        .disabled(!state.isEnabled(.cycleRepeat))

#if os(macOS)
        Divider()

        Button(DulcetStrings.menuVolumeUp) { store.playerVolume.raise() }
            .keyboardShortcut(.upArrow, modifiers: [.command])
            .disabled(store.playerVolume.level >= 1)

        Button(DulcetStrings.menuVolumeDown) { store.playerVolume.lower() }
            .keyboardShortcut(.downArrow, modifiers: [.command])
            .disabled(store.playerVolume.level <= 0)
#endif

        Divider()

        Button(DulcetStrings.seekForward15Seconds) {
            perform(.seekForward)
        }
        .keyboardShortcut(.rightArrow, modifiers: [.command, .option])
        .disabled(!state.isEnabled(.seekForward))

        Button(DulcetStrings.seekBackward15Seconds) {
            perform(.seekBackward)
        }
        .keyboardShortcut(.leftArrow, modifiers: [.command, .option])
        .disabled(!state.isEnabled(.seekBackward))

        Divider()

        Button(DulcetStrings.menuShowNowPlaying) {
            store.selectDestination(.nowPlaying)
        }
        .keyboardShortcut("f", modifiers: [.command, .shift])
        .disabled(store.nowPlayingTrackID == nil)
    }

    private var state: DulcetPlaybackMenuState {
        DulcetPlaybackMenuState(nowPlaying: store.snapshot.nowPlaying)
    }

    private var canPlaySelected: Bool {
#if os(macOS)
        store.songSelection.canPlaySelected
#else
        false
#endif
    }

    private func playSelected() {
#if os(macOS)
        store.songSelection.playSelected()
#endif
    }

    private var playPauseTitle: String {
        store.snapshot.nowPlaying?.isPlaying == true ? DulcetStrings.pause : DulcetStrings.play
    }

    private var shuffleTitle: String {
        if store.snapshot.nowPlaying?.shuffleEnabled == true {
            return DulcetStrings.turnShuffleOff
        }
        return DulcetStrings.turnShuffleOn
    }

    private var repeatTitle: String {
        let mode = switch store.snapshot.nowPlaying?.repeatMode {
        case .all: DulcetStrings.repeatAll
        case .one: DulcetStrings.repeatOne
        case .off, nil: DulcetStrings.repeatOff
        }
        return DulcetStrings.repeatMenuValue(mode)
    }

    private func perform(_ command: DulcetPlaybackMenuCommand) {
        guard let intent = state.action(for: command) else { return }
        store.sendPlaybackControl(intent)
    }
}
#endif
