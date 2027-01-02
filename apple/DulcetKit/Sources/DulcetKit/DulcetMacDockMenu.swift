#if os(macOS)
import AppKit

/// The menu of the app's icon in the Dock: the playing song and what can be done with it, as in Music.
@MainActor
public final class DulcetMacDockMenu: NSObject {
    private let store: DulcetPresentationStore

    public init(store: DulcetPresentationStore) { self.store = store }

    /// Made anew each time it opens.
    public func make() -> NSMenu {
        let player = store.snapshot.nowPlaying
        let menu = NSMenu()
        menu.autoenablesItems = false
        if let song = player?.current {
            for line in [song.title, song.artistNames.formatted(.list(type: .and, width: .narrow))] where !line.isEmpty {
                menu.addItem(withTitle: line, action: nil, keyEquivalent: "").isEnabled = false
            }
            menu.addItem(.separator())
        }
        add(player?.isPlaying == true ? DulcetStrings.pause : DulcetStrings.play, .playPause, to: menu)
        add(DulcetStrings.next, .next, to: menu)
        add(DulcetStrings.previous, .previous, to: menu)
        menu.addItem(.separator())
        add(DulcetStrings.shuffle, .toggleShuffle, to: menu).state = player?.shuffleEnabled == true ? .on : .off
        return menu
    }

    @discardableResult
    private func add(_ title: String, _ command: DulcetPlaybackMenuCommand, to menu: NSMenu) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: #selector(choose), keyEquivalent: "")
        item.target = self
        item.representedObject = command
        item.isEnabled = DulcetPlaybackMenuState(nowPlaying: store.snapshot.nowPlaying).isEnabled(command)
            || command == .playPause && store.songSelection.canPlaySelected
        menu.addItem(item)
        return item
    }

    @objc private func choose(_ item: NSMenuItem) {
        guard let command = item.representedObject as? DulcetPlaybackMenuCommand else { return }
        let state = DulcetPlaybackMenuState(nowPlaying: store.snapshot.nowPlaying)
        if let intent = state.action(for: command) {
            store.sendPlaybackControl(intent)
        } else if command == .playPause {
            // Nothing is loaded: the selected song, as Play in the menu bar.
            store.songSelection.playSelected()
        }
    }
}
#endif
