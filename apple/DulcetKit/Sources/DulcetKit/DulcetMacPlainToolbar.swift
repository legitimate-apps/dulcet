import SwiftUI

extension View {
    /// A toolbar menu's symbol in the label colour, as the toolbar's buttons are. Off its glass, a
    /// Mac menu takes the app's accent instead (OBSERVED in the front window on macOS 26.6).
    /// Elsewhere the menu keeps what it had.
    @ViewBuilder
    func dulcetToolbarMenuTint() -> some View {
#if os(macOS) || os(iOS)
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
    private static let all = NSHashTable<DulcetPlainToolbarView>.weakObjects()
    private var toolbarObservation: NSKeyValueObservation?
    /// A photo is behind the toolbar: its buttons take their glass back, to be read over anything.
    private var isOverPicture = false

    static func setOverPicture(_ isOver: Bool, in window: NSWindow?) {
        for view in all.allObjects where view.window === window && view.isOverPicture != isOver {
            view.isOverPicture = isOver
            window?.toolbar?.items.forEach(view.style)
        }
    }

    override init(frame: NSRect) {
        super.init(frame: frame)
        Self.all.add(self)
    }

    @available(*, unavailable) required init?(coder: NSCoder) { fatalError("Not used from a nib") }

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
        toolbar.items.forEach(style)
        NotificationCenter.default.addObserver(self, selector: #selector(willAddItem), name: name, object: toolbar)
    }

    @objc private func willAddItem(_ notification: Notification) {
        // Before the item is drawn, so a pushed page's buttons never flash their glass.
        (notification.userInfo?["item"] as? NSToolbarItem).map(style)
    }

    private func style(_ item: NSToolbarItem) {
        // SwiftUI's own item for a field in the middle has no view yet when it is added.
        guard !(item is NSSearchToolbarItem), !item.itemIdentifier.rawValue.hasSuffix("SearchItem") else { return }
        // The sidebar's own button is not over the page. SwiftUI's has a longer name than AppKit's.
        let isBordered = isOverPicture && !item.itemIdentifier.rawValue.localizedCaseInsensitiveContains("toggleSidebar")
        if item.isBordered != isBordered { item.isBordered = isBordered }
    }
}

/// Tells the window's toolbar whether a photo is behind it.
struct DulcetToolbarOverPicture: NSViewRepresentable {
    let isOver: Bool

    final class Probe: NSView {
        var isOver = false { didSet { if isOver != oldValue { tell() } } }
        override func hitTest(_ point: NSPoint) -> NSView? { nil }
        override func viewWillMove(toWindow newWindow: NSWindow?) {
            super.viewWillMove(toWindow: newWindow)
            if newWindow == nil, isOver { DulcetPlainToolbarView.setOverPicture(false, in: window) }
        }
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if window != nil { tell() }
        }
        private func tell() { DulcetPlainToolbarView.setOverPicture(isOver, in: window) }
    }

    func makeNSView(context: Context) -> Probe {
        let view = Probe()
        view.isOver = isOver
        return view
    }

    func updateNSView(_ view: Probe, context: Context) { view.isOver = isOver }
}

/// Over a photo AppKit turns a toolbar item light or dark with what is behind its glass, and a button's
/// symbol follows. A menu's keeps the window's look (OBSERVED on macOS 26.7: a black symbol on black glass
/// over a dark forest), so this gives it the item's. The menu's arrow takes no colour and is left out.
struct DulcetToolbarMenuFollowsItsGlass: ViewModifier {
    @State private var isDark = false

    func body(content: Content) -> some View {
        content
            .menuIndicator(.hidden)
            .tint(isDark ? .white : .primary)
            .background { DulcetToolbarItemLook(isDark: $isDark).accessibilityHidden(true) }
    }
}

/// Tells whether AppKit drew the toolbar item this is in dark.
private struct DulcetToolbarItemLook: NSViewRepresentable {
    @Binding var isDark: Bool

    final class Probe: NSView {
        var changed: (Bool) -> Void = { _ in }
        private var observation: NSKeyValueObservation?
        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            // The item's own view has the look AppKit chose; what SwiftUI puts in it can keep the window's.
            let items = window?.toolbar?.items.compactMap(\.view) ?? []
            let item = sequence(first: self as NSView, next: \.superview).first(where: items.contains)
            observation = item?.observe(\.effectiveAppearance, options: [.initial, .new]) { [weak self] item, _ in
                MainActor.assumeIsolated {
                    let isDark = item.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
                    // Not during the layout that changed it.
                    DispatchQueue.main.async { self?.changed(isDark) }
                }
            }
        }
    }

    func makeNSView(context: Context) -> Probe { Probe() }
    func updateNSView(_ view: Probe, context: Context) {
        view.changed = { if isDark != $0 { isDark = $0 } }
    }
}
#endif
