#if os(macOS)
import AppKit
import SwiftUI

/// What the player bar opens beside the page, one at a time, as in Music.
enum DulcetMacSidePanel: String {
    case lyrics, queue

    func symbol(isOpen: Bool) -> String {
        switch self {
        case .lyrics: isOpen ? "quote.bubble.fill" : "quote.bubble"
        case .queue: "list.bullet"
        }
    }

    var showTitle: String { self == .lyrics ? DulcetStrings.lyricsShow : DulcetStrings.showUpNext }
    var hideTitle: String { self == .lyrics ? DulcetStrings.lyricsHide : DulcetStrings.hideUpNext }
}

extension DulcetPresentationStore {
    func toggleSidePanel(_ panel: DulcetMacSidePanel) { showSidePanel(sidePanel == panel ? nil : panel) }

    func showSidePanel(_ panel: DulcetMacSidePanel?) {
        sidePanel = panel
        sidebarMemory?.sidePanel = panel
    }
}

/// The panel's column at the window's trailing edge. The player has its own lyrics and queue, so the
/// column stands aside while the player shows.
///
/// It stands beside the whole split view: a page pushed in the detail column covers anything else in
/// that column (macOS 27.3), and an inspector there kept the page it first showed.
struct DulcetMacSidePanelColumn: ViewModifier {
    let store: DulcetPresentationStore
    @State private var available: CGFloat = 0
    @State private var room = DulcetMacPanelRoom()

    private var panel: DulcetMacSidePanel? {
        store.selectedDestination == .nowPlaying || !store.readerOwnsLibrary ? nil : room.isMade ? store.sidePanel : nil
    }

    func body(content: Content) -> some View {
        HStack(spacing: 0) {
            content.frame(maxWidth: .infinity)
            if let panel {
                Divider().ignoresSafeArea()
                DulcetMacPanelContent(store: store, panel: panel)
                    .frame(width: DulcetMacPanelRoom.panelWidth(windowWidth: available))
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("dulcet.side-panel.\(panel.rawValue)")
            }
        }
        .background(Color.dulcetWindow)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { available = $0 }
        .background { DulcetMacWindowReader { room.window = $0 }.accessibilityHidden(true) }
        .onAppear {
            room.isMade = store.sidePanel != nil
            guard store.sidePanel == nil, let panel = store.sidebarMemory?.sidePanel else { return }
            // The window comes back as wide as it was with its panel.
            room.panelComesBack = true
            store.sidePanel = panel
        }
        .onChange(of: store.sidePanel != nil) { _, isOpen in room.panelChanged(isOpen: isOpen) }
        .onChange(of: store.selectedDestination == .nowPlaying) { _, isPlayer in if !isPlayer { room.holdWidth() } }
    }
}

/// The window makes room for the panel at its edge, as Music's does, so the page keeps its width. It
/// gives the room back when the panel closes, unless someone has resized the window since.
@MainActor @Observable
final class DulcetMacPanelRoom {
    @ObservationIgnored weak var window: NSWindow?
    @ObservationIgnored var panelComesBack = false
    /// The panel stands once there is room for it.
    var isMade = false
    @ObservationIgnored private var made: (width: CGFloat, windowWidth: CGFloat)?
    /// The window came back with the room it once made for the panel.
    @ObservationIgnored private var cameWithRoom = false

    static func panelWidth(windowWidth: CGFloat) -> CGFloat {
        min(DulcetMetrics.macSidePanelMaxWidth, max(DulcetMetrics.macSidePanelMinWidth, windowWidth * DulcetMetrics.macSidePanelShare))
    }

    /// The window's frame with a panel beside the page, nil when the screen has no room for it.
    static func frame(making room: CGFloat, beside frame: CGRect, on screen: CGRect) -> CGRect? {
        guard frame.width + room <= screen.width else { return nil }
        var wider = frame
        wider.size.width += room
        wider.origin.x = max(screen.minX, min(frame.minX, screen.maxX - wider.width))
        return wider
    }

    func panelChanged(isOpen: Bool) {
        if panelComesBack {
            panelComesBack = false
            cameWithRoom = isOpen
            isMade = isOpen
            return
        }
        // Inside SwiftUI's update the window grew by the panel twice (OBSERVED on macOS 26.7).
        DispatchQueue.main.async { [self] in
            resizeWindow(isOpen: isOpen)
            isMade = isOpen
        }
    }

    /// The player gives the sidebar its place back, and AppKit made the window wider by it (OBSERVED on macOS 26.7).
    func holdWidth() {
        guard let window, !window.styleMask.contains(.fullScreen), let content = window.contentView else { return }
        let width = content.widthAnchor.constraint(equalToConstant: content.frame.width)
        width.priority = .init(999)
        width.isActive = true
        Task {
            try? await Task.sleep(for: .milliseconds(500))
            width.isActive = false
        }
    }

    private func resizeWindow(isOpen: Bool) {
        guard let window, window.isVisible, !window.styleMask.contains(.fullScreen), let screen = window.screen else { return }
        if isOpen {
            // The panel's share is of the window with the panel in it.
            let share = DulcetMetrics.macSidePanelShare
            let room = Self.panelWidth(windowWidth: window.frame.width / (1 - share)).rounded()
            guard let frame = Self.frame(making: room, beside: window.frame, on: screen.visibleFrame) else { return }
            window.setFrame(frame, display: true)
            made = (room, frame.width)
        } else {
            defer { (made, cameWithRoom) = (nil, false) }
            let width = window.frame.width
            let room = made.map { abs(width - $0.windowWidth) < 1 ? $0.width : 0 }
                // A window as wide as the screen never made room.
                ?? (cameWithRoom && width < screen.visibleFrame.width ? Self.panelWidth(windowWidth: width).rounded() : 0)
            guard room > 0 else { return }
            var frame = window.frame
            frame.size.width = max(window.minSize.width, width - room)
            window.setFrame(frame, display: true)
        }
    }
}

/// The window a view is in.
private struct DulcetMacWindowReader: NSViewRepresentable {
    let found: (NSWindow?) -> Void

    final class Probe: NSView {
        var found: (NSWindow?) -> Void = { _ in }
        override func hitTest(_ point: NSPoint) -> NSView? { nil }
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            found(window)
        }
    }

    func makeNSView(context: Context) -> Probe {
        let view = Probe()
        view.found = found
        return view
    }

    func updateNSView(_ view: Probe, context: Context) {}
}

/// What a panel holds.
struct DulcetMacPanelContent: View {
    let store: DulcetPresentationStore
    let panel: DulcetMacSidePanel

    var body: some View {
        switch panel {
        case .lyrics: lyrics
        case .queue: queue
        }
    }

    @ViewBuilder private var lyrics: some View {
        if let player = store.snapshot.nowPlaying {
            DulcetLivePlaybackTime(store: store) { elapsed in
                DulcetLyricsPanel(
                    track: player.current,
                    elapsed: elapsed,
                    isPlaying: player.isPlaying,
                    progressing: player.phase == .progressing,
                    lineColor: .primaryTextOnWindow,
                    canSeek: player.seekability == .seekable,
                    onSeek: { store.sendPlaybackControl(.seek($0)) }
                )
            }
            .padding(.horizontal, DulcetSpacing.md)
        } else {
            nothing(DulcetStrings.lyricsNothingPlaying)
        }
    }

    @ViewBuilder private var queue: some View {
        if let player = store.snapshot.nowPlaying, !player.queueEntries.isEmpty {
            DulcetUpNextList(
                nowPlaying: player,
                onEdit: store.editQueue,
                autoplay: store.listening.map { listening in
                    DulcetAutoplayToggle(isOn: listening.autoplayEnabled, isActive: player.autoplayActive) { store.setAutoplay($0) }
                },
                showsCurrentTrack: false,
                currentNowPlaying: { [store] in store.snapshot.nowPlaying }
            )
            .scrollContentBackground(.hidden)
            .dulcetQueueDropTarget(store: store, cornerRadius: DulcetMetrics.artworkCornerRadius)
            .dulcetSongRequests(for: player.queue)
        } else {
            nothing(DulcetQueueStrings.nothingUpNext)
        }
    }

    private func nothing(_ text: String) -> some View {
        Text(text)
            .dulcetForeground(.secondaryTextOnWindow)
            .multilineTextAlignment(.center)
            .padding(DulcetSpacing.md)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// View > Show Lyrics and Show Up Next, by Music's keys.
public struct DulcetMacSidePanelCommands: Commands {
    private let store: DulcetPresentationStore

    public init(store: DulcetPresentationStore) { self.store = store }

    public var body: some Commands {
        CommandGroup(after: .sidebar) { DulcetMacSidePanelMenuItems(store: store) }
    }
}

private struct DulcetMacSidePanelMenuItems: View {
    let store: DulcetPresentationStore

    var body: some View {
        item(.queue).keyboardShortcut("u", modifiers: [.command, .option])
        item(.lyrics).keyboardShortcut("u", modifiers: [.command, .control])
        Divider()
        DulcetMacRefreshMenuItem(store: store)
        Divider()
    }

    private func item(_ panel: DulcetMacSidePanel) -> some View {
        // The player has a queue and lyrics of its own, and the keys are for those while it shows.
        let isPlayer = store.selectedDestination == .nowPlaying
        return Button((isPlayer ? store.playerPanel : store.sidePanel) == panel ? panel.hideTitle : panel.showTitle) {
            if isPlayer { store.askedPlayerPanel = panel } else { store.toggleSidePanel(panel) }
        }
        .disabled(!store.readerOwnsLibrary || isPlayer && store.snapshot.nowPlaying == nil)
    }
}
#endif
