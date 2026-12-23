#if os(macOS)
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

    private var panel: DulcetMacSidePanel? {
        store.selectedDestination == .nowPlaying || !store.readerOwnsLibrary ? nil : store.sidePanel
    }

    func body(content: Content) -> some View {
        HStack(spacing: 0) {
            content.frame(maxWidth: .infinity)
            if let panel {
                Divider().ignoresSafeArea()
                DulcetMacPanelContent(store: store, panel: panel)
                    .frame(width: min(DulcetMetrics.macSidePanelMaxWidth,
                                      max(DulcetMetrics.macSidePanelMinWidth, available * DulcetMetrics.macSidePanelShare)))
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("dulcet.side-panel.\(panel.rawValue)")
            }
        }
        .background(Color.dulcetWindow)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { available = $0 }
        .onAppear { if store.sidePanel == nil { store.sidePanel = store.sidebarMemory?.sidePanel } }
    }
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
    }

    private func item(_ panel: DulcetMacSidePanel) -> some View {
        Button(store.sidePanel == panel ? panel.hideTitle : panel.showTitle) { store.toggleSidePanel(panel) }
            .disabled(!store.readerOwnsLibrary || store.selectedDestination == .nowPlaying)
    }
}
#endif
