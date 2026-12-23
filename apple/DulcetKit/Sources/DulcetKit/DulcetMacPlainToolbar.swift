import SwiftUI

extension View {
    /// A toolbar menu's symbol in the label colour, as the toolbar's buttons are. Off its glass, a
    /// Mac menu takes the app's accent instead (OBSERVED in the front window on macOS 26.6).
    /// Elsewhere the menu keeps what it had.
    @ViewBuilder
    func dulcetToolbarMenuTint() -> some View {
#if os(macOS)
        tint(.primary)
#else
        self
#endif
    }
}

#if os(macOS)
import AppKit

extension View {
    /// The window's toolbar buttons as plain symbols on the bar, with no Liquid Glass capsule of
    /// their own: the bar is already glass, and a capsule on it read as a container in a container.
    ///
    /// `sharedBackgroundVisibility(.hidden)` does this for an item the app declares, but the
    /// sidebar and Back buttons are SwiftUI's own and take no such modifier. It sets
    /// `isBordered` to false on the AppKit item (OBSERVED on macOS 27.2), so this sets the same
    /// property on every item in the window, as each is added. Search keeps its field, and the
    /// systems before 26, which draw no glass, keep their toolbar as it was.
    @ViewBuilder
    func dulcetPlainWindowToolbar() -> some View {
        if #available(macOS 26, *) {
            background { DulcetPlainToolbarInstaller().accessibilityHidden(true) }
        } else {
            self
        }
    }
}

private struct DulcetPlainToolbarInstaller: NSViewRepresentable {
    func makeNSView(context: Context) -> DulcetPlainToolbarView { DulcetPlainToolbarView() }
    func updateNSView(_ view: DulcetPlainToolbarView, context: Context) {}
}

/// Follows the toolbar of the window it is in. SwiftUI attaches the toolbar after the view, and
/// makes new items for each page it opens.
final class DulcetPlainToolbarView: NSView {
    private var toolbarObservation: NSKeyValueObservation?

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        toolbarObservation = window?.observe(\.toolbar, options: [.initial, .new]) { [weak self] window, _ in
            MainActor.assumeIsolated { self?.follow(window.toolbar) }
        }
        if window == nil { follow(nil) }
    }

    private func follow(_ toolbar: NSToolbar?) {
        let name = NSToolbar.willAddItemNotification
        NotificationCenter.default.removeObserver(self, name: name, object: nil)
        guard let toolbar else { return }
        toolbar.items.forEach(Self.makePlain)
        NotificationCenter.default.addObserver(self, selector: #selector(willAddItem), name: name, object: toolbar)
    }

    @objc private func willAddItem(_ notification: Notification) {
        // Before the item is drawn, so a pushed page's buttons never flash their glass.
        (notification.userInfo?["item"] as? NSToolbarItem).map(Self.makePlain)
    }

    static func makePlain(_ item: NSToolbarItem) {
        // SwiftUI's own item for a field in the middle has no view yet when it is added.
        guard !(item is NSSearchToolbarItem), !item.itemIdentifier.rawValue.hasSuffix("SearchItem"),
              item.isBordered else { return }
        item.isBordered = false
    }
}
#endif
