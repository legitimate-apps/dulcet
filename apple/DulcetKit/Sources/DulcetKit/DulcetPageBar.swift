import SwiftUI

/// Where a library page's own control stands in the toolbar, in this order.
enum DulcetPageBarPlace: Int, CaseIterable { case people, action, sort, more }

extension View {
    /// A library page's own control in the toolbar.
    ///
    /// On the Mac the page only says what it has, and its stack shows it, so the toolbar and its buttons
    /// stay while the page changes.
    func dulcetPageBarItem<Item: View>(_ place: DulcetPageBarPlace, isShown: Bool = true,
                                       @ViewBuilder _ item: () -> Item) -> some View {
#if os(macOS)
        let item: AnyView? = isShown ? AnyView(item()) : nil
        return transformPreference(DulcetMacPageBar.self) { if let item { $0.items[place] = item } }
#else
        let item = item()
        return toolbar { if isShown { ToolbarItem(placement: .primaryAction) { item } } }
#endif
    }
}

#if !os(tvOS)
/// A page's More in the toolbar.
///
/// The Mac makes a toolbar menu's items as soon as the menu is there, and the page came only after them.
/// They follow once the pointer is on the button, or a second after the page.
struct DulcetPageMoreMenu<Items: View>: View {
    let identifier: String
    @ViewBuilder let items: () -> Items
#if os(macOS)
    @State private var hasItems = false
#endif

    var body: some View {
        // Built from a title: a Mac menu with a custom label reached accessibility as no element at all.
        Menu(DulcetStrings.more, systemImage: "ellipsis") {
#if os(macOS)
            if hasItems { items() }
#else
            items()
#endif
        }
        .accessibilityLabel(DulcetStrings.more)
        .accessibilityIdentifier(identifier)
#if os(macOS)
        .onHover { if $0 { hasItems = true } }
        .task {
            guard !hasItems, (try? await Task.sleep(for: .seconds(1))) != nil else { return }
            hasItems = true
        }
#endif
    }
}
#endif

extension View {
    /// What View > Refresh does on this page of the Mac. The page has no button for it: it reads itself again when opened.
    func dulcetMacRefresh(_ refresh: @escaping () -> Void) -> some View {
#if os(macOS)
        modifier(DulcetMacRefreshes(refresh: refresh))
#else
        self
#endif
    }
}

#if os(macOS)
import AppKit

private struct DulcetMacRefreshes: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    @Environment(\.dulcetKeptPage) private var kept
    @State private var isCounted = false
    let refresh: () -> Void
    private var isShown: Bool { kept?.isShown ?? true }

    func body(content: Content) -> some View {
        content
            .onAppear { count(isShown) }
            .onDisappear { count(false) }
            .onChange(of: isShown) { _, shown in count(shown) }
            .onChange(of: store?.pageRefreshes) { _, _ in if isShown { refresh() } }
    }

    private func count(_ counts: Bool) {
        guard counts != isCounted else { return }
        isCounted = counts
        store?.refreshablePages += counts ? 1 : -1
    }
}

struct DulcetMacRefreshMenuItem: View {
    let store: DulcetPresentationStore

    var body: some View {
        Button(DulcetStrings.homeRefresh) { store.pageRefreshes += 1 }
            .keyboardShortcut("r", modifiers: .command)
            .disabled(store.refreshablePages == 0)
    }
}

/// What the page on screen has in the toolbar.
struct DulcetMacPageBar: PreferenceKey {
    struct Find {
        let text: Binding<String>
        let title: String
    }

    var items: [DulcetPageBarPlace: AnyView] = [:]
    var find: Find?

    static var defaultValue: DulcetMacPageBar { DulcetMacPageBar() }

    static func reduce(value: inout DulcetMacPageBar, nextValue: () -> DulcetMacPageBar) {
        let next = nextValue()
        value.items.merge(next.items) { first, _ in first }
        value.find = value.find ?? next.find
    }
}

/// Shows what the page inside has in the toolbar. Around a stack's root it goes outside of what gives each page
/// its identity, so the toolbar outlives the page.
struct DulcetMacShowsPageBar: ViewModifier {
    /// Not while the player covers the page.
    var isShown = true

    func body(content: Content) -> some View {
        content.backgroundPreferenceValue(DulcetMacPageBar.self) { page in
            let bar = isShown ? page : DulcetMacPageBar()
            ZStack {
                Color.clear.toolbar {
                    // On the right on every page: where a page hides its title, its buttons went to the left edge.
                    ToolbarItem(placement: .primaryAction) { Spacer() }
                    slot(bar.items[.people])
                    slot(bar.items[.action])
                    slot(bar.items[.sort])
                    slot(bar.items[.more])
                }
                if let find = bar.find {
                    Color.clear.searchable(text: find.text, placement: .toolbar, prompt: Text(find.title))
                        .background { DulcetMacFindLetsGo(title: find.title) }
                }
            }
        }
    }

    /// One item of the bar, whatever stands in it. SwiftUI makes a new item for another type of view, looking also
    /// inside `AnyView` but not into a stack, and hides one it keeps (OBSERVED on macOS 26.7).
    @ToolbarContentBuilder private func slot(_ item: AnyView?) -> some ToolbarContent {
        if #available(macOS 15, *) {
            ToolbarItem(placement: .primaryAction) { ZStack { item } }.hidden(item == nil)
        } else if let item {
            ToolbarItem(placement: .primaryAction) { ZStack { item } }
        }
    }
}

/// Takes the keyboard out of the find field when another page has it: it was there for what the page before listed.
private struct DulcetMacFindLetsGo: NSViewRepresentable {
    let title: String

    final class Probe: NSView {
        var title: String?
        override func hitTest(_ point: NSPoint) -> NSView? { nil }
    }

    func makeNSView(context: Context) -> Probe { Probe() }

    func updateNSView(_ view: Probe, context: Context) {
        defer { view.title = title }
        guard let before = view.title, before != title,
              view.window?.toolbar?.items.contains(where: { $0.dulcetSearchField?.currentEditor() != nil }) == true
        else { return }
        view.window?.makeFirstResponder(nil)
    }
}
#endif
