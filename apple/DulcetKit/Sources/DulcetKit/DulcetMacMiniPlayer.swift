#if os(macOS)
import AppKit
import SwiftUI

/// The Mini Player: the player bar's controls in a small window of its own, over the other windows
/// unless Window > Keep Mini Player on Top is off, as in Music.
public struct DulcetMacMiniPlayer: View {
    public static let windowID = "dulcet.mac.miniPlayer"
    public static let title = DulcetStrings.miniPlayerWindow
    /// Music's, for its MiniPlayer.
    public static let shortcut = KeyboardShortcut("m", modifiers: [.command, .option])
    fileprivate static let onTopKey = "dulcet.mac.miniPlayer.onTop"
    private static let identifier = "dulcet.miniPlayer"

    private let store: DulcetPresentationStore
    @Environment(\.openWindow) private var openWindow
    @AppStorage("dulcet.mac.miniPlayer.largeCover") private var showsLargeCover = true
    @AppStorage(Self.onTopKey) private var staysOnTop = true
    @State private var panel: DulcetMacSidePanel?
    @State private var isScrubbing = false
    @State private var isHovering = false
    @State private var isBuffering = false
    @State private var titleBarHeight: CGFloat = 0

    public init(store: DulcetPresentationStore) { self.store = store }

    private var player: DulcetNowPlaying? { store.snapshot.playbackFailed ? nil : store.snapshot.nowPlaying }

    public var body: some View {
        VStack(spacing: 0) {
            if showsLargeCover {
                cover(size: DulcetMetrics.macMiniPlayerWidth)
            }
            VStack(spacing: DulcetSpacing.sm) {
                song
                DulcetMacPlayerTransport(store: store, spacing: DulcetSpacing.sm, identifier: Self.identifier)
                DulcetMacPlayerExtras(store: store, openPanel: panel, onPanel: { panel = panel == $0 ? nil : $0 },
                                      spacing: DulcetSpacing.md, identifier: Self.identifier)
            }
            .padding(DulcetSpacing.md)
            // Without the large cover the window's buttons need their own line.
            .padding(.top, showsLargeCover ? 0 : DulcetSpacing.md)
            if let panel {
                Divider()
                DulcetMacPanelContent(store: store, panel: panel)
                    .environment(\.dulcetShowsLibrary, showMainWindow)
                    .frame(height: DulcetMetrics.macMiniPlayerPanelHeight)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("\(Self.identifier).panel.\(panel.rawValue)")
            }
        }
        .frame(width: DulcetMetrics.macMiniPlayerWidth)
        .overlay(alignment: .topTrailing) { mainWindowButton }
        // Under the title bar, and the window no taller than that leaves it: ignoring the safe area
        // would keep the bar's height empty at the bottom.
        .padding(.top, -titleBarHeight)
        .onGeometryChange(for: CGFloat.self) { $0.safeAreaInsets.top } action: { titleBarHeight = $0 }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnRegularMaterial)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .dulcetBufferingCue(for: store.snapshot.nowPlaying, shown: $isBuffering)
        .onHover { isHovering = $0 }
        .background(DulcetMacMiniPlayerWindow(floats: staysOnTop))
        .environment(store)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(Self.identifier)
    }

    // MARK: The song

    private var song: some View {
        let words = DulcetNowPlayingBarWords(snapshot: store.snapshot, waitsFor: store.playbackFailureReason, group: store.groupWait)
        return VStack(spacing: DulcetSpacing.xs) {
            HStack(spacing: DulcetSpacing.sm) {
                if !showsLargeCover { cover(size: DulcetMetrics.macMiniPlayerCoverSize) }
                VStack(alignment: .leading, spacing: 0) {
                    Text(store.showsNowPlayingBar ? words.title : DulcetStrings.miniPlayerNothing)
                        .font(.headline)
                        .accessibilityIdentifier("\(Self.identifier).title")
                    Text(line(words)).font(.subheadline).dulcetForeground(.secondaryTextOnWindow)
                }
                .lineLimit(1)
                .frame(maxWidth: .infinity, alignment: .leading)
                .help(tooltip(words))
                if store.groupWait != nil { DulcetLeaveGroupButton(store: store) }
                if let player {
                    DulcetNowPlayingMoreMenu(player: player) { showMainWindow() }.equatable()
                }
            }
            .frame(minHeight: DulcetMetrics.macMiniPlayerCoverSize)
            .dulcetMacNowPlayingMenu(player) { showMainWindow() }
            Group {
                if let player {
                    DulcetMacPlayerBarProgress(store: store, player: player, showsTimes: true, identifier: Self.identifier,
                                               isScrubbing: $isScrubbing)
                }
            }
            // Kept while nothing plays, so that the window does not grow with the first song.
            .frame(height: DulcetMetrics.macPlayerBarTimesHeight)
        }
    }

    private func line(_ words: DulcetNowPlayingBarWords) -> String {
        guard store.showsNowPlayingBar else { return " " }
        return [words.subtitle, player?.current.albumTitle].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " — ")
    }

    private func tooltip(_ words: DulcetNowPlayingBarWords) -> String {
        [words.title, line(words)].joined(separator: "\n")
    }

    /// Pressing the cover makes it large or small.
    private func cover(size: CGFloat) -> some View {
        let isLarge = size == DulcetMetrics.macMiniPlayerWidth
        return Button { showsLargeCover.toggle() } label: {
            Group {
                if let player {
                    DulcetPlayerTrackArtwork(artwork: player.current.artwork, size: size)
                } else {
                    Rectangle().fill(Color.dulcetControl)
                        .overlay {
                            Image(systemName: "music.note")
                                .font(isLarge ? .largeTitle : .title2)
                                .dulcetForeground(.secondaryTextOnControl)
                        }
                }
            }
            .frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: isLarge ? 0 : DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous))
            .overlay {
                if isBuffering {
                    ProgressView().controlSize(.small).padding(DulcetSpacing.xxs).background(.regularMaterial, in: Circle())
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(isLarge ? DulcetStrings.miniPlayerSmallCover : DulcetStrings.miniPlayerLargeCover)
        .accessibilityLabel(isLarge ? DulcetStrings.miniPlayerSmallCover : DulcetStrings.miniPlayerLargeCover)
        .accessibilityIdentifier("\(Self.identifier).cover")
    }

    // MARK: Back to the window

    private var mainWindowButton: some View {
        Button(action: showMainWindow) {
            Image(systemName: "macwindow")
                .font(.callout)
                .frame(width: DulcetMetrics.macMiniPlayerWindowButtonSize, height: DulcetMetrics.macMiniPlayerWindowButtonSize)
                .background(.regularMaterial, in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .padding(DulcetSpacing.xs)
        .opacity(isHovering || !showsLargeCover ? 1 : 0)
        .help(DulcetStrings.miniPlayerMainWindow)
        .accessibilityLabel(DulcetStrings.miniPlayerMainWindow)
        .accessibilityIdentifier("\(Self.identifier).mainWindow")
    }

    private func showMainWindow() { DulcetMacMainWindow.shared.show(openWindow) }
}

/// The library's window, which Switch to Mini Player puts away rather than closes, so that it comes back
/// as it was left: from the menu, from the Mini Player, and when that is closed.
@MainActor
@Observable
public final class DulcetMacMainWindow {
    public static let shared = DulcetMacMainWindow()
    public static let id = "dulcet.mac.main"
    fileprivate private(set) var isPutAway = false

    /// SwiftUI names a window after its scene.
    private var window: NSWindow? {
        NSApp.windows.first { $0.identifier?.rawValue.hasPrefix(Self.id) == true && (isPutAway || $0.isVisible || $0.isMiniaturized) }
    }

    func putAway() {
        guard let window else { return }
        isPutAway = true
        window.orderOut(nil)
    }

    fileprivate func show(_ open: OpenWindowAction?) {
        if let window {
            window.deminiaturize(nil)
            window.makeKeyAndOrderFront(nil)
        } else {
            open?(id: Self.id)
        }
        isPutAway = false
    }
}

/// What SwiftUI has no word for on macOS 14: the window stands over the others or among them, and is
/// moved by pressing anywhere between its controls.
private struct DulcetMacMiniPlayerWindow: NSViewRepresentable {
    let floats: Bool

    func makeNSView(context: Context) -> WindowView { WindowView() }
    func updateNSView(_ view: WindowView, context: Context) { view.floats = floats }

    final class WindowView: NSView {
        var floats = true { didSet { window?.level = floats ? .floating : .normal } }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            guard let window else { return }
            window.level = floats ? .floating : .normal
            window.isMovableByWindowBackground = true
            // It opens with no control ringed: Tab begins at the first.
            Task { [weak window] in window?.makeFirstResponder(nil) }
            NotificationCenter.default.addObserver(self, selector: #selector(closes), name: NSWindow.willCloseNotification, object: window)
        }

        @objc private func closes() {
            if DulcetMacMainWindow.shared.isPutAway { DulcetMacMainWindow.shared.show(nil) }
        }
    }
}

/// Window > Switch to Mini Player, or back from it, and Keep Mini Player on Top. Mini Player itself is in
/// that menu as every window is.
public struct DulcetMacMiniPlayerCommands: Commands {
    @Environment(\.openWindow) private var openWindow
    @Environment(\.dismissWindow) private var dismissWindow
    @AppStorage(DulcetMacMiniPlayer.onTopKey) private var staysOnTop = true

    public init() {}

    public var body: some Commands {
        CommandGroup(after: .windowSize) {
            Button(DulcetStrings.appName) { DulcetMacMainWindow.shared.show(openWindow) }
                .keyboardShortcut("0", modifiers: .command)
            let isSwitched = DulcetMacMainWindow.shared.isPutAway
            Button(isSwitched ? DulcetStrings.miniPlayerSwitchBack : DulcetStrings.miniPlayerSwitch) {
                if isSwitched {
                    dismissWindow(id: DulcetMacMiniPlayer.windowID)
                } else {
                    openWindow(id: DulcetMacMiniPlayer.windowID)
                    DulcetMacMainWindow.shared.putAway()
                }
            }
            .keyboardShortcut("m", modifiers: [.command, .shift])
            Toggle(DulcetStrings.miniPlayerOnTop, isOn: $staysOnTop)
        }
    }
}
#endif
