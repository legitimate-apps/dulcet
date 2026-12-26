#if os(macOS)
import AppKit
import Observation
import SwiftUI

/// Whether a page that is kept (Home, New) is the one on screen. An object, not a value in the environment: every
/// view of a page asks its environment again when a value there changes, which took longer than showing the page.
@MainActor
@Observable
final class DulcetMacKeptPage {
    fileprivate(set) var isShown = false
    /// Turned off, so that the Tab key passes it by. That goes through every button of the page and would hold up
    /// the next page, so it waits for the first Tab.
    fileprivate(set) var isOff = false
}

/// The Tab key goes to everything SwiftUI has laid out, also in a page at opacity 0.
@MainActor
private final class DulcetMacTabKey {
    private var monitor: Any?

    /// `prepare` says whether there was something to turn off. The key then comes again once that is done.
    func watch(prepare: @escaping () -> Bool) {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { event in
            guard event.keyCode == 48, prepare() else { return event }
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(50)) { NSApp.postEvent(event, atStart: true) }
            return nil
        }
    }

    func stop() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
    }
}

/// Says when the Mac runs short of memory.
@MainActor
private final class DulcetMacMemoryShortage {
    private var source: (any DispatchSourceMemoryPressure)?

    func watch(_ act: @escaping @MainActor () -> Void) {
        guard source == nil else { return }
        let source = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: .main)
        source.setEventHandler { MainActor.assumeIsolated(act) }
        source.resume()
        self.source = source
    }

    func stop() {
        source?.cancel()
        source = nil
    }
}

extension EnvironmentValues {
    /// Set inside a kept page.
    @Entry var dulcetKeptPage: DulcetMacKeptPage?
}

/// Home and New, kept from the first time they are opened: going back to one finds it as it was left, at once and
/// scrolled to the same place, as in Music. While another page shows, a kept one reads nothing and takes no clicks.
/// The two hold about 100 MB, and are given up when the Mac runs short of memory.
struct DulcetMacStandingPages: View {
    /// Nil while another page shows.
    let shown: DulcetSidebarDestination?
    let onShelves: ([DulcetListenNowShelf: [DulcetReaderItem]]) -> Void
    @State private var home = DulcetMacKeptPage()
    @State private var new = DulcetMacKeptPage()
    @State private var opened: Set<DulcetSidebarDestination> = []
    @State private var tabKey = DulcetMacTabKey()
    @State private var shortage = DulcetMacMemoryShortage()

    static func keeps(_ destination: DulcetSidebarDestination) -> Bool { [.listenNow, .browse].contains(destination) }

    var body: some View {
        ZStack {
            if stands(.listenNow) {
                DulcetListenNowView()
                    .onPreferenceChange(DulcetListenNowShelfItems.self) { onShelves($0) }
                    .environment(\.dulcetKeptPage, home)
                    .modifier(DulcetMacStandsBehind(page: home, isShown: shown == .listenNow))
            }
            if stands(.browse) {
                DulcetStorefrontView()
                    .environment(\.dulcetKeptPage, new)
                    .modifier(DulcetMacStandsBehind(page: new, isShown: shown == .browse))
            }
        }
        .onChange(of: shown, initial: true) { _, page in
            if let page, !opened.contains(page) { opened.insert(page) }
            if home.isShown != (page == .listenNow) { home.isShown = page == .listenNow }
            if new.isShown != (page == .browse) { new.isShown = page == .browse }
            for page in [home, new] where page.isShown && page.isOff { page.isOff = false }
        }
        .onAppear {
            tabKey.watch {
                let behind = [home, new].filter { !$0.isShown && !$0.isOff }
                behind.forEach { $0.isOff = true }
                return !behind.isEmpty
            }
            shortage.watch {
                let onScreen: [DulcetSidebarDestination] = (home.isShown ? [.listenNow] : []) + (new.isShown ? [.browse] : [])
                if !opened.isSubset(of: onScreen) { opened = opened.intersection(onScreen) }
            }
        }
        .onDisappear {
            tabKey.stop()
            shortage.stop()
        }
    }

    private func stands(_ page: DulcetSidebarDestination) -> Bool { shown == page || opened.contains(page) }
}

/// The pages the player was opened over: unseen, and without keyboard, clicks and VoiceOver.
struct DulcetMacUnderPlayer: ViewModifier {
    let isCovered: Bool
    let player: AnyView?

    func body(content: Content) -> some View {
        content
            .disabled(isCovered)
            .opacity(isCovered ? 0 : 1)
            .allowsHitTesting(!isCovered)
            .accessibilityHidden(isCovered)
            .overlay { player }
    }
}

private struct DulcetMacStandsBehind: ViewModifier {
    let page: DulcetMacKeptPage
    let isShown: Bool

    func body(content: Content) -> some View {
        content
            .disabled(page.isOff && !isShown)
            .opacity(isShown ? 1 : 0)
            .allowsHitTesting(isShown)
            .accessibilityHidden(!isShown)
            .zIndex(isShown ? 1 : 0)
    }
}
#endif
