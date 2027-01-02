import DulcetKit
import AppKit
import SwiftUI

@main
struct DulcetMacApp: App {
    @NSApplicationDelegateAdaptor private var delegate: DulcetMacAppDelegate
    @State private var presentation: DulcetPresentationStore
    private let downloadController: DulcetCoreDownloadController?
#if DEBUG
    @State private var downloadHandoff: DulcetDebugDownloadHandoff?
#endif

    init() {
#if DEBUG
        // Apply capture appearance to every native window, including the Settings scene.
        // A root view's preferredColorScheme does not reach a separate Settings window.
        let arguments = ProcessInfo.processInfo.arguments
        if arguments.contains("-dulcet-debug-dark-mode") {
            NSApplication.shared.appearance = NSAppearance(named: .darkAqua)
        } else if arguments.contains("-dulcet-debug-light-mode") {
            NSApplication.shared.appearance = NSAppearance(named: .aqua)
        }
#endif
        // One main window, as in Music: without this the View menu offers "Show Tab Bar" and "Show All Tabs".
        NSWindow.allowsAutomaticWindowTabbing = false
        let composition = DulcetMacProduction.makeComposition()
        composition.store.sidebarMemory = DulcetMacSidebarMemory()
        composition.store.playerVolume.remember(in: .standard)
        _presentation = State(initialValue: composition.store)
        downloadController = composition.downloads
        delegate.dockMenu = DulcetMacDockMenu(store: composition.store)
#if DEBUG
        // A read-only observation seam for the app-hosted relaunch proof. The test
        // observes this launch's composition; it supplies no account at launch.
        DulcetMacProduction.recordLaunchedStore(composition.store)
        // The killed-process download proof launches this app as a process of its own, so the
        // account and the download it asks for arrive as launch arguments, and only with the
        // proof's namespace active.
        _downloadHandoff = State(initialValue: DulcetDebugDownloadHandoff.start(
            controller: composition.downloads,
            store: composition.store
        ))
        if DulcetDownloadHandoffProbe.namespace != nil || ProcessInfo.processInfo.arguments.contains("-dulcet-debug-connect-account") {
            DulcetDebugLaunchAccount.connect(composition.store)
        }
#endif
    }

    var body: some Scene {
        WindowGroup(id: DulcetMacMainWindow.id) {
            DulcetMacProduction.makeRootView(store: presentation)
#if DEBUG
                .overlay(alignment: .bottomTrailing) {
                    if let downloadHandoff {
                        DulcetDebugDownloadHandoffOverlay(probe: downloadHandoff)
                    }
                }
#endif
        }
        .defaultSize(width: initialWindowSize.width, height: initialWindowSize.height)
        .windowToolbarStyle(.unifiedCompact)
        .commands {
            DulcetPlaybackCommands(store: presentation)
            DulcetLibraryCommands(store: presentation)
            DulcetMacSidePanelCommands(store: presentation)
            DulcetMacMiniPlayerCommands()
        }
        .backgroundTask(.urlSession(
            DulcetCoreDownloadController.productionBackgroundSessionIdentifier
        )) {
#if DEBUG
            DulcetDebugDownloadHandoff.recordBackgroundEvents()
#endif
            await downloadController?.handleBackgroundSessionEvents()
        }
        // Window > Mini Player.
        Window(DulcetMacMiniPlayer.title, id: DulcetMacMiniPlayer.windowID) {
            DulcetMacMiniPlayer(store: presentation)
        }
        .windowStyle(.hiddenTitleBar)
        .windowResizability(.contentSize)
        .defaultPosition(.topTrailing)
        .keyboardShortcut(DulcetMacMiniPlayer.shortcut)
        // Dulcet > Settings…: the streaming quality (spec §12.5), also on the Connection screen.
        Settings {
            DulcetSettingsView(store: presentation)
        }
        .windowResizability(.contentSize)
    }

    private var initialWindowSize: CGSize {
        let preferred = CGSize(width: 1180, height: 760)
        guard let visible = NSScreen.main?.visibleFrame.size else { return preferred }
        // Keep the preferred desktop size on larger displays, while leaving space for window
        // chrome and placement on smaller ones. An oversized default can restore off screen.
        return CGSize(width: min(preferred.width, visible.width - 32),
                      height: min(preferred.height, visible.height - 32))
    }
}

@MainActor
private final class DulcetMacAppDelegate: NSObject, NSApplicationDelegate {
    var dockMenu: DulcetMacDockMenu?

    func applicationDockMenu(_ sender: NSApplication) -> NSMenu? { dockMenu?.make() }
}

/// The single production composition root shared by the application and its app-hosted control.
@MainActor
enum DulcetMacProduction {
#if DEBUG
    private(set) static weak var launchedPresentationStore: DulcetPresentationStore?

    static func recordLaunchedStore(_ store: DulcetPresentationStore) {
        launchedPresentationStore = store
    }
#endif
    static func makeComposition() -> DulcetMacProductionComposition {
        DulcetAppleProduction.makeMacComposition()
    }

    static func makePresentationStore() -> DulcetPresentationStore {
        makeComposition().store
    }

    static func makeRootView(store: DulcetPresentationStore) -> some View {
        DulcetRootView(store: store)
            .frame(minWidth: 900, minHeight: 600)
            .dulcetMenuBarShareHost(store: store)
    }
}
