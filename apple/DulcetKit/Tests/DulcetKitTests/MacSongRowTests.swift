#if os(macOS)
import AppKit
import SwiftUI
import Testing
@testable import DulcetKit

/// The rules behind the Mac's song lists that a break would hide: who gets Space, and what the
/// selection does. Clicks and arrow keys need a running app, so they are not driven here.
@Suite(.serialized)
@MainActor
struct MacSongRowTests {
    @Test
    func playStartsTheSelectedSongAndTheSelectionGoesWithThePage() {
        let store = DulcetPresentationStore(source: DulcetDeterministicDataSource())
        let song = DulcetProviderItemID(providerInstanceID: "fixture", rawID: "song")
        var played = 0
        store.songSelection.select(.init(song: song, index: 1), menu: { AnyView(EmptyView()) }) { played += 1 }
        #expect(played == 0, "Selecting a song must not play it")
        #expect(store.songSelection.canPlaySelected)
        store.songSelection.playSelected()
        #expect(played == 1)

        var pages = 0
        store.pageWillShow = { pages += 1 }
        store.selectDestination(.radio)
        #expect(pages == 1, "The window hears of another page before it shows")
        #expect(store.songSelection.selected == nil)
        store.songSelection.playSelected()
        #expect(played == 1, "A song on a page that was left must not start")
    }

    @Test
    func playlistPlaybackUsesTheDisplayedSongsWhenTheWindowAlsoHoldsArtistsAndAlbums() {
        func entry(_ kind: String, _ raw: String) -> DulcetReaderItem {
            DulcetReaderItem(
                kind: kind, providerInstanceID: "fixture", rawID: raw, title: raw,
                artistName: nil, artistRawID: nil, albumTitle: nil, albumRawID: nil,
                year: nil, genre: nil, durationMilliseconds: 180_000, songCount: nil,
                albumCount: nil, discNumber: nil, trackNumber: nil,
                sourceContainer: kind == "track" ? "Mp3" : nil, artworkKey: nil, owner: nil,
                favourite: nil, rating: nil, playCount: nil,
                playability: kind == "track" ? "streamable" : nil,
                detailComplete: true, metadataMissing: false, local: false
            )!
        }
        let window = DulcetLibraryWindow(
            stored: [entry("artist", "ar1"), entry("album", "al1"), entry("track", "s1"), entry("track", "s2"), entry("track", "s3")],
            header: nil
        )
        let songs = window.items.filter { $0.kind == .track }
        let rows = DulcetMacPlaylistRow.rows(of: DulcetMacPlaylistRow.listed(songs: songs, in: window))
        let picked = DulcetMacPlaylistRow.playback(startingAt: rows[2], songs: songs, in: window)
        #expect(picked.tracks.map(\.id.rawID) == ["s1", "s2", "s3"])
        #expect(picked.startIndex == 2)

        let arranged = [songs[2], songs[0], songs[1]]
        let arrangedRows = DulcetMacPlaylistRow.rows(of: DulcetMacPlaylistRow.listed(arranged: arranged, songs: songs, in: window))
        let moved = DulcetMacPlaylistRow.playback(startingAt: arrangedRows[0], arranged: arranged, songs: songs, in: window)
        #expect(moved.tracks.map(\.id.rawID) == ["s3", "s1", "s2"])
        #expect(moved.startIndex == 0)
    }

    @Test
    func spaceGoesToTheMenuExceptFromATextFieldOrAControlThePersonReached() throws {
        // The application first: a window made before it is unknown to it.
        let application = NSApplication.shared
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 300, height: 200),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        let (space, list, text, button) = (DulcetMacSpaceKeyView(), FocusedList(), NSTextView(), FocusedControl())
        [space, list, text, button].forEach { window.contentView?.addSubview($0) }
        let menu = PlaybackMenu()
        let before = application.mainMenu
        application.mainMenu = menu.bar
        defer { application.mainMenu = before }

        /// Whether the menu took the key.
        func press(_ characters: String, isRepeat: Bool = false) throws -> Bool {
            space.handle(try #require(NSEvent.keyEvent(
                with: .keyDown, location: .zero, modifierFlags: [], timestamp: 0, windowNumber: window.windowNumber,
                context: nil, characters: characters, charactersIgnoringModifiers: characters, isARepeat: isRepeat,
                keyCode: characters == " " ? 49 : characters == "\t" ? 48 : 0
            ))) == nil
        }

        #expect(window.makeFirstResponder(list))
        #expect(window.firstResponder === list)
        #expect(try press(" "))
        #expect(menu.presses == 1)
        #expect(try press(" ", isRepeat: true))
        #expect(menu.presses == 1, "Holding Space down is one press")
        #expect(try !press("a"), "Letters stay with the list's type-to-select")

        #expect(window.makeFirstResponder(text))
        #expect(try !press(" "), "A space typed into a text field must stay there")
        #expect(menu.presses == 1)

        #expect(window.makeFirstResponder(button))
        #expect(try press(" "), "A control that was given the keyboard as its page opened must not take Space")
        #expect(menu.presses == 2)
        #expect(try !press("\t"))
        #expect(try !press(" "), "Space presses the control Tab reached")
        #expect(try !press("a"))
        #expect(try !press(" "), "It answers Space for as long as it has the keyboard")
        let other = FocusedControl()
        window.contentView?.addSubview(other)
        #expect(window.makeFirstResponder(other))
        #expect(try press(" "), "A control that got the keyboard when the one Tab reached went away must not take Space")
        #expect(menu.presses == 3)

    }

    /// SwiftUI passes the keyboard to a control by itself when the view that had it goes with its page.
    @Test
    func aPageOpensWithoutTheKeyboardOnAControl() async throws {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 300, height: 200),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        let (space, list, text, song, control) = (DulcetMacSpaceKeyView(), FocusedList(), NSTextView(), FocusedControl(), FocusedControl())
        [space, list, text, song, control].forEach { window.contentView?.addSubview($0) }

        for holder in [list, text] {
            #expect(window.makeFirstResponder(holder))
            space.pageWillShow()
            #expect(window.firstResponder === holder, "A list or a text field keeps the keyboard")
        }

        #expect(window.makeFirstResponder(song))
        space.pageWillShow()
        #expect(window.firstResponder === window)
        #expect(window.makeFirstResponder(control))
        for _ in 0..<200 where window.firstResponder === control { try await Task.sleep(for: .milliseconds(5)) }
        #expect(window.firstResponder === window, "The page's first control must not keep what it was given")
        #expect(window.makeFirstResponder(control))
        try await Task.sleep(for: .milliseconds(30))
        #expect(window.firstResponder === control, "Only the one move of the opening page is undone")

        space.songIsSelected = { true }
        space.pageWillShow()
        #expect(window.makeFirstResponder(song))
        try await Task.sleep(for: .milliseconds(30))
        #expect(window.firstResponder === song, "The song a page opened to show keeps the keyboard")
    }
}

/// A list with no rows would leave the keyboard with the window.
private final class FocusedList: NSOutlineView {
    override var acceptsFirstResponder: Bool { true }
}

private final class FocusedControl: NSView {
    override var acceptsFirstResponder: Bool { true }
}

@MainActor
private final class PlaybackMenu: NSObject {
    let bar = NSMenu()
    var presses = 0

    override init() {
        super.init()
        let playback = NSMenu(title: "Playback")
        let item = NSMenuItem(title: "Play", action: #selector(play), keyEquivalent: " ")
        item.keyEquivalentModifierMask = []
        item.target = self
        playback.addItem(item)
        let holder = NSMenuItem(title: "Playback", action: nil, keyEquivalent: "")
        holder.submenu = playback
        bar.addItem(holder)
    }

    @objc private func play() { presses += 1 }
}
#endif
