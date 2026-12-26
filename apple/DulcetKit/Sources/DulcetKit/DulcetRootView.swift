#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if os(tvOS)
import UIKit
#endif

public enum DulcetRenderVariant: Sendable {
    case standard
    case deliberatelyBadControl
}

public struct DulcetRootView: View {
    @Bindable private var store: DulcetPresentationStore
    @Environment(\.scenePhase) private var scenePhase
    private let variant: DulcetRenderVariant

    public init(
        store: DulcetPresentationStore,
        variant: DulcetRenderVariant = .standard
    ) {
        self.store = store
        self.variant = variant
        // A search result opens inside Search, at every width of a window.
        if !store.searchKeepsPages { store.searchKeepsPages = true }
#if !os(iOS)
        // One place at a time, and Library's pages listed beside them: in the Mac's sidebar, in a column on Apple TV.
        if !store.sidebarListsLibrary { store.sidebarListsLibrary = true }
#endif
    }

#if os(iOS)
    @StateObject private var playerTransition = DulcetPlayerTransition()
#endif

    @State private var accountPresented = false
#if !os(tvOS)
    /// The song of a link that was opened, kept until somebody is signed in to look for it.
    @State private var songLink: DulcetSongLink?
    /// The square of a television, kept until the account is there.
    @State private var servicesLink: DulcetJoinLink?

    private func open(_ url: URL?) {
        if let link = url.flatMap(DulcetSongLink.init(url:)) { songLink = link }
#if os(macOS)
        store.accountInSettings = !store.showsOnlySignIn
#endif
        guard let link = url.flatMap(DulcetJoinLink.init(url:)) else { return }
        if case .services = link { servicesLink = link; return }
        if store.joining?.open(link) == true { showAccount() }
    }

    private func showAccount() {
#if os(iOS)
        accountPresented = true
#else
        // Signed out, the form is the window.
        if !store.showsOnlySignIn { openAccount(store) }
#endif
    }
#if os(macOS)
    private let openAccount = DulcetAccountOpener()
#endif
#endif
    @State private var accountReturnDestination: DulcetSidebarDestination = .listenNow

    @Environment(\.dynamicTypeSize) private var preferredTextSize
    private var proofTextSize: DynamicTypeSize {
#if DEBUG
        if ProcessInfo.processInfo.arguments.contains("-dulcet-debug-largest-text") { return .accessibility5 }
#endif
        return preferredTextSize
    }

    private var proofColorScheme: ColorScheme? {
#if DEBUG
        let arguments = ProcessInfo.processInfo.arguments
        if arguments.contains("-dulcet-debug-dark-mode") { return .dark }
        if arguments.contains("-dulcet-debug-light-mode") { return .light }
#endif
        return nil
    }

#if os(macOS)
    /// The person's own choice. The window remembers how it stood at the end, which is without a sidebar when the player was open.
    @AppStorage("dulcet.sidebar.hidden") private var hidesSidebar = false
    private var playerFillsWindow: Bool { store.selectedDestination == .nowPlaying }

    private var macColumns: some View {
        NavigationSplitView(columnVisibility: Binding(
            // The player takes the whole window, as Music's does; the sidebar is back as it was when it closes.
            get: { playerFillsWindow || hidesSidebar ? .detailOnly : .all },
            set: { if !playerFillsWindow { hidesSidebar = $0 == .detailOnly } }
        )) {
            DulcetMacSidebar(store: store)
        } detail: {
            // The Mac's now-playing bar floats over the detail column as glass, and
            // the sidebar keeps the window's full height beside it.
            DulcetMacSetSize { DulcetDestinationStack(store: store, barPlacement: .detailColumn) }
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { store.pageColumn = $0 }
        }
        .navigationSplitViewStyle(.balanced)
        .modifier(DulcetMacSidePanelColumn(store: store))
        .modifier(DulcetMacStandingPlayerBar(store: store))
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetPlaybackFeedback(store: store)
    }
#endif

    public var body: some View {
#if os(macOS)
        DulcetMacSetSize(smallest: DulcetMetrics.macSmallestWindow) {
            if variant == .deliberatelyBadControl {
                DulcetDeliberatelyBadControlView(snapshot: store.snapshot)
            } else {
                ZStack {
                    Color.dulcetWindow.ignoresSafeArea()
                    if store.showsOnlySignIn {
                        DulcetAccountConnectionView(store: store).dulcetMacTitleHeadsPage()
                    } else {
                        macColumns
                    }
                }
            }
        }
        .modifier(DulcetLibrarySessionChrome(store: store, scenePhase: scenePhase,
                                             showsLibraryPresentations: songLink == nil,
                                             showsAccountAlerts: !store.settingsWindowOpen && songLink == nil))
        .dulcetServiceHintSheet(store: store)
        .modifier(DulcetServicesLinkOpener(link: $servicesLink, store: store, closeAccount: {}, openAccount: showAccount))
        .modifier(DulcetServiceHintWatch(store: store, scenePhase: scenePhase))
        .dulcetSongLinkSheet($songLink, store: store)
        .onOpenURL(perform: open)
        .onContinueUserActivity(NSUserActivityTypeBrowsingWeb) { open($0.webpageURL) }
        // A link opens in the window that is there, not in one more.
        .handlesExternalEvents(preferring: ["*"], allowing: ["*"])
        .preferredColorScheme(proofColorScheme)
        .environment(\.dynamicTypeSize, proofTextSize)
        .environment(store)
        .background(DulcetMacSpaceKey(store: store))
        .modifier(DulcetMacPlaylistDialogs(store: store))
        .modifier(DulcetMacSongInfoSheet(store: store))
        .id(store.accountPresentationID)
        .onChange(of: store.librarySession?.account?.providerInstanceID) { old, _ in
            if old != nil { songLink = nil }
            store.resetReaderNavigation()
        }
        .modifier(DulcetJoinNotice(model: store.joining))
        .modifier(DulcetNewDeviceQuestion(store: store))
        .dulcetPlainWindowToolbar()
        .tint(.dulcetAccent)
        .dulcetUIProofMarkers()
#elseif os(iOS)
        Group {
            if variant == .deliberatelyBadControl {
                DulcetDeliberatelyBadControlView(snapshot: store.snapshot)
            } else {
                DulcetIOSShell(store: store, songLink: $songLink, playerTransition: playerTransition)
            }
        }
        .environment(\.dulcetOpenAccount, { accountPresented = true })
        .onChange(of: accountPresented) { _, shows in if !shows { store.joining?.accountClosed() } }
        .modifier(DulcetJoinNotice(model: store.joining, shows: !accountPresented))
        .modifier(DulcetNewDeviceQuestion(store: store, shows: !accountPresented && !playerTransition.isPresented && songLink == nil))
        .sheet(isPresented: $accountPresented, onDismiss: { store.accountPageClosed() }) {
            NavigationStack {
                DulcetAccountConnectionView(store: store)
            }
            .dulcetAccountAlerts(store: store)
            .environment(\.dulcetCloseAccount, { accountPresented = false })
            .environment(store)
            .presentationDetents([.large])
            .presentationDragIndicator(.visible)
        }
        .onChange(of: store.selectedDestination, initial: true) { previous, current in
            if current == .settings {
                accountReturnDestination = previous == .settings ? .listenNow : previous
                store.navigate(to: accountReturnDestination)
                accountPresented = true
            }
        }
        .modifier(DulcetLibrarySessionChrome(store: store, scenePhase: scenePhase,
                                             showsLibraryPresentations: !playerTransition.isPresented && songLink == nil && !accountPresented))
        // The player shows it itself while it is up.
        .dulcetSongLinkSheet($songLink, store: store, isActive: !playerTransition.isPresented && !accountPresented)
        .dulcetServiceHintSheet(store: store, isActive: !playerTransition.isPresented && !accountPresented)
        .modifier(DulcetServicesLinkOpener(link: $servicesLink, store: store, closeAccount: { accountPresented = false }, openAccount: showAccount))
        .modifier(DulcetServiceHintWatch(store: store, scenePhase: scenePhase))
        .onOpenURL(perform: open)
        .onContinueUserActivity(NSUserActivityTypeBrowsingWeb) { open($0.webpageURL) }
        .onChange(of: songLink != nil && store.readerOwnsLibrary) { _, shows in if shows { accountPresented = false } }
        .onChange(of: store.demosBegun) { accountPresented = false }
        .preferredColorScheme(proofColorScheme)
        .environment(\.dynamicTypeSize, proofTextSize)
        .environment(store)
        .tint(.dulcetAccent)
        .dulcetUIProofMarkers()
#elseif os(tvOS)
        Group {
            if variant == .deliberatelyBadControl {
                DulcetDeliberatelyBadControlView(snapshot: store.snapshot)
            } else {
                ZStack {
                    Color.dulcetWindow.ignoresSafeArea()
                    DulcetTVSectionNavigation(store: store)
                        .dulcetForeground(.primaryTextOnWindow)
                }
                // Up Next on tvOS edits the queue too; a refusal there is said, as on the others.
                // There is no now-playing bar on tvOS, so the root draws the notices itself,
                // along the bottom edge, clear of the section bar at the top.
                .dulcetPlaybackFeedback(store: store, isActive: !store.playerCoversPage, drawsNotices: true)
            }
        }
        // The player shows them itself while it covers the page.
        .modifier(DulcetLibrarySessionChrome(store: store, scenePhase: scenePhase,
                                             showsLibraryPresentations: !store.playerCoversPage))
        .modifier(DulcetJoinNotice(model: store.joining, shows: !store.playerCoversPage))
        .dulcetServiceHintSheet(store: store, isActive: !store.playerCoversPage)
        .modifier(DulcetServiceHintWatch(store: store, scenePhase: scenePhase))
        .preferredColorScheme(proofColorScheme)
        .environment(\.dynamicTypeSize, proofTextSize)
        .environment(store)
        .tint(.dulcetAccent)
#endif
    }
}

/// What the library session needs from the app's root: the foreground state, its notices, and
/// the sign-out offer.
private struct DulcetLibrarySessionChrome: ViewModifier {
    @Bindable var store: DulcetPresentationStore
    let scenePhase: ScenePhase
    var showsLibraryPresentations = true
    var showsAccountAlerts: Bool? = nil

    func body(content: Content) -> some View {
        content
#if !os(macOS)
            // The Mac draws them above the player bar, where they cover no title.
            .dulcetLibraryNotices(store: store, isActive: showsLibraryPresentations)
#endif
            .dulcetAccountAlerts(store: store, isActive: showsAccountAlerts ?? showsLibraryPresentations)
            .dulcetPlaylistSheets(store: store, isActive: showsLibraryPresentations)
#if !os(macOS)
            // The same account's pages read again by themselves when its reader is made anew; another account's are other pages.
            .onChange(of: store.librarySession?.account?.providerInstanceID) { _, _ in store.resetReaderNavigation() }
#endif
            // Foreground is "not in the background": an inactive app -- another window in
            // front, a system sheet -- still shows its library and keeps it current (§16.14).
            .onAppear {
                store.librarySession?.setForeground(scenePhase != .background)
                if scenePhase == .active { store.verifyStoredDownloads() }
            }
            .onChange(of: scenePhase) { _, phase in
                store.librarySession?.setForeground(phase != .background)
                if phase == .active { store.verifyStoredDownloads() }
            }
    }
}

#if os(macOS)
/// Fixed-composition sibling of ``DulcetRootView`` for offscreen evidence rendering.
///
/// `NavigationSplitView` places its sidebar in a separate AppKit compositor subtree, which
/// `NSHostingView.cacheDisplay` does not include. This view keeps the exact sidebar and state
/// surfaces while making their fixed capture boundary explicit.
public struct DulcetCaptureView: View {
    @Bindable private var store: DulcetPresentationStore
    private let variant: DulcetRenderVariant

    public init(
        store: DulcetPresentationStore,
        variant: DulcetRenderVariant = .standard
    ) {
        self.store = store
        self.variant = variant
    }

    public var body: some View {
        Group {
            if variant == .deliberatelyBadControl {
                DulcetDeliberatelyBadControlView(snapshot: store.snapshot)
            } else {
                GeometryReader { geometry in
                    HStack(spacing: 0) {
                        DulcetMacSidebar(store: store)
                            .frame(width: 232)
                            .fixedSize(horizontal: true, vertical: false)
                            .zIndex(1)
                        Divider()
                        DulcetStateSurface(
                            store: store,
                            allowsProgrammaticFocus: false
                        )
                        .id(store.snapshot.state.rawValue)
                        .frame(
                            width: max(0, geometry.size.width - 233),
                            height: geometry.size.height
                        )
                        .clipped()
                        .zIndex(0)
                    }
                    .frame(
                        width: geometry.size.width,
                        height: geometry.size.height,
                        alignment: .leading
                    )
                }
                .background(Color.dulcetWindow)
                .dulcetForeground(.primaryTextOnWindow)
            }
        }
        .environment(store)
        // The app root's tint, so the capture draws accent-driven controls as the app does.
        .tint(.dulcetAccent)
    }
}
#endif

/// Where remote focus goes on Apple TV when a section arrives without the person choosing it,
/// until the person moves focus themselves.
///
/// Two arrivals leave focus with nowhere to be but the section bar. At launch the bar is the
/// first focusable row on screen, so the focus engine's own first pass puts focus on the control
/// for the section already showing, where Select does nothing. And when the app changes section
/// for itself -- activating a search result opens Now Playing -- the control that held focus goes
/// away, and the engine again falls back to the bar. In both, the arriving section's own control
/// claims focus instead. The content can arrive after the engine's pass, so the claim stays open
/// while focus is only where the engine put it, and closes as soon as the person moves focus:
/// along the bar, down out of it, with the exit button, or by choosing a section on the bar,
/// which keeps focus on the bar where they put it.
///
/// Platform-neutral so its decisions are testable off the device; only Apple TV installs one.
@MainActor
@Observable
final class DulcetArrivalFocus {
    /// True while an arriving section's control should take focus: from launch, and again after
    /// the app changed section for itself, until a claim lands or the person moves focus.
    private(set) var pending = true
    /// Whether the section bar holds focus, as the shell last reported it.
    private(set) var barHoldsFocus = false
    /// The section the person last chose on the bar, until the change it asks for arrives.
    private var chosenOnBar: DulcetSidebarDestination?
    private var acceptsAutomaticArrival = true
    /// When focus last landed in the section, on the monotonic clock: a duration is all it is
    /// ever used for.
    @ObservationIgnored private var claimLandedAt: ContinuousClock.Instant?
    /// How often the person has moved focus by direction.
    @ObservationIgnored private(set) var moves = 0
    @ObservationIgnored private let clock: @MainActor () -> ContinuousClock.Instant
    /// How long a landed claim must have held focus before focus reaching the bar is the
    /// person's own (the exit button), not native tab restoration following the claim.
    static let restorationWindow: Duration = .seconds(1.5)

    init(clock: @escaping @MainActor () -> ContinuousClock.Instant = { ContinuousClock.now }) {
        self.clock = clock
    }

    /// True while a section's own control should take focus from the bar.
    var wantsSectionFocus: Bool { pending && barHoldsFocus }

    /// Whether focus is still where the app put it: nothing has moved it by direction or by the
    /// exit button since this section arrived.
    var focusIsStillTheApps: Bool { acceptsAutomaticArrival }

    /// Whether the bar's request for another section came from focus and not from the person. The
    /// app has just changed section and nothing has moved focus by direction since, so focus landing
    /// on a bar item cannot be a choice of that item.
    func isFocusRestoration(requesting requested: DulcetSidebarDestination, showing: DulcetSidebarDestination) -> Bool {
        requested != showing && pending && acceptsAutomaticArrival
    }

    /// The section bar's focused control changed. Focus arriving on the bar from nowhere is the
    /// focus engine placing it; focus leaving a bar control -- to another bar control or into a
    /// section -- is a move, by the person or by a claim that already landed.
    func sectionBarFocusChanged(wasOnBar: Bool, isOnBar: Bool) {
        if wasOnBar { pending = false }
        barHoldsFocus = isOnBar
    }

    /// Native tab restoration may follow a content control's initial claim. An automatic
    /// update is not a remote move; keep accepting arrival until the person navigates.
    func nativeFocusChanged(isOnBar: Bool, directional: Bool) {
        if directional {
            acceptsAutomaticArrival = false
            moves += 1
        }
        // The exit button carries no direction. Focus reaching the bar long after a claim landed
        // is that press, not restoration, and the claim must not pull it back to the content
        // (run 41905413098: six Menu presses, focus bouncing on Listen Now's first tile).
        if isOnBar, let landed = claimLandedAt, landed.duration(to: clock()) > Self.restorationWindow {
            acceptsAutomaticArrival = false
        }
        // Focus can land on any of the section's controls, not only the one that claimed it, and
        // only that one reports through its own binding (Listen Now settles on a tile).
        if !isOnBar { claimLandedAt = clock() }
        barHoldsFocus = isOnBar
        pending = isOnBar && acceptsAutomaticArrival
    }

    /// A section's own control reports that it now holds focus.
    func sectionControlFocused() {
        pending = false
        claimLandedAt = clock()
    }

    /// The person chose a section on the bar; its arrival leaves focus on the bar.
    func sectionChosenOnBar(_ destination: DulcetSidebarDestination) {
        pending = false
        acceptsAutomaticArrival = false
        chosenOnBar = destination
    }

    /// The section showing changed. One the person chose on the bar settles focus there; any
    /// other change is the app's own, and the arriving section is asked to take focus.
    func sectionChanged(to destination: DulcetSidebarDestination) {
        pending = destination != chosenOnBar
        acceptsAutomaticArrival = pending
        chosenOnBar = nil
        claimLandedAt = nil
    }

    /// The person pressed the exit button.
    func settle() {
        pending = false
        acceptsAutomaticArrival = false
    }
}

/// Asked for while a page is still arriving or a menu closes, focus is lost without a sign, and the engine
/// leaves it on the section bar or on the page's first control. This asks until it has held for a moment, and
/// leaves off as soon as the person moves it or it is no longer `wanted`.
@MainActor func dulcetHoldFocus(
    after wait: Duration = .zero,
    interval: Duration = .milliseconds(150),
    unlessMoved arrivalFocus: DulcetArrivalFocus?,
    while wanted: () -> Bool,
    isFocused: () -> Bool,
    setFocused: (Bool) -> Void
) async {
    let moves = arrivalFocus?.moves
    if wait > .zero { try? await Task.sleep(for: wait) }
    var held = 0
    for _ in 0..<20 where held < 3 {
        guard !Task.isCancelled, wanted(), arrivalFocus?.moves == moves else { return }
        setFocused(true)
        try? await Task.sleep(for: interval)
        guard !Task.isCancelled, wanted(), arrivalFocus?.moves == moves else { return }
        held = isFocused() ? held + 1 : 0
    }
}

#if os(tvOS)
@MainActor func dulcetHoldFocus(_ focused: FocusState<Bool>.Binding, after wait: Duration = .zero,
                                unlessMoved arrivalFocus: DulcetArrivalFocus?, while wanted: () -> Bool) async {
    await dulcetHoldFocus(after: wait, unlessMoved: arrivalFocus, while: wanted,
                          isFocused: { focused.wrappedValue }, setFocused: { focused.wrappedValue = $0 })
}

/// The platform tab bar owns section appearance and remote navigation.
private struct DulcetTVSectionNavigation: View {
    @Bindable var store: DulcetPresentationStore
    @State private var arrivalFocus = DulcetArrivalFocus()
    /// The section whose page is drawn. Where the app goes by itself, the page follows once the bar has had
    /// focus: with focus passed from page to page, the bar goes on marking the section left.
    @State private var drawn: DulcetSidebarDestination?
    /// Until the player over a page is really gone, the bar can't have focus.
    @State private var coverIsUp = false
    @Namespace private var arrivalScope
    @Environment(\.resetFocus) private var resetFocus

    var body: some View {
        TabView(selection: Binding(get: { store.sectionOnBar }, set: {
#if DEBUG
            DulcetNativeTrace.arrival("selection request=\($0) from=\(store.selectedDestination)")
#endif
            // The player lies over the bar too, and nobody chooses anything on it there.
            if store.playerCoversPage { return }
            // Starting a search result takes its tile away, focus falls to the bar's old section,
            // and that would carry the player straight back (OBSERVED in CI run 42168030221).
            if arrivalFocus.isFocusRestoration(requesting: $0, showing: store.sectionOnBar) { return }
            if arrivalFocus.barHoldsFocus {
                arrivalFocus.sectionChosenOnBar($0)
                // Listen Now has no Refresh control on Apple TV: choosing it refreshes it.
                if $0 == .listenNow, store.selectedDestination != .listenNow {
                    store.librarySession?.reconnect()
                }
            }
            store.navigate(to: $0)
        })) {
            ForEach(store.destinations(DulcetSidebarDestination.allCases)) { destination in
                // The page of the row chosen in Library's column is the stack's root, not a page pushed on one.
                NavigationStack(path: Binding(
                    get: { store.pagesOnStack(of: destination) },
                    set: { store.stackShows($0, in: destination) }
                )) {
                    Group {
                        if store.sectionOnBar == destination, drawn == nil || drawn == destination {
                            DulcetStateSurface(store: store, section: destination)
                        } else { Color.clear }
                    }
                    .background {
                        if store.selectedDestination == .library, !store.canGoBackInLibrary,
                           let library = store.librarySession?.myLibrary,
                           library.availability == .available, library.albums.isEmpty,
                           library.artists.isEmpty, library.songs.isEmpty {
                            DulcetTVStationaryTabBar()
                        }
                    }
                    .navigationDestination(for: DulcetReaderRoute.self) { route in
                        DulcetReaderRouteView(route: route).environment(\.dulcetReaderPage, route)
                            .background { DulcetTVPushedPageFocus(isTop: store.readerPath.last == route) }
                            // This handler belongs only to a pushed page. Read the live path
                            // when Menu arrives; a nil action captured during registration
                            // lets the remote leave the app while this page is still visible.
                            .onExitCommand {
                                store.navigationBindingReceipt("DulcetTVSectionNavigation.exit",
                                    oldPath: String(describing: store.readerPath),
                                    newPath: String(describing: route), outcome: "remote-menu")
                                store.goBackInLibrary()
                            }
                    }
                }
                .tabItem {
                    // Words for the sections and a glass for search, as in Apple's own apps: the bar has no
                    // room for a symbol beside each word.
                    if destination == .search {
                        Image(systemName: destination.symbolName)
                            .accessibilityLabel(destination.windowTitle)
                            .accessibilityIdentifier("dulcet.tab.\(destination.rawValue)")
                    } else if destination == .settings {
                        Image(systemName: "person.crop.circle")
                            .accessibilityLabel(DulcetStrings.accountSection)
                            .accessibilityIdentifier("dulcet.tab.\(destination.rawValue)")
                    } else {
                        Text(destination.windowTitle)
                            .accessibilityIdentifier("dulcet.tab.\(destination.rawValue)")
                    }
                }
                .tag(destination)
            }
        }
        .focusScope(arrivalScope)
        .environment(\.dulcetTVArrivalScope, arrivalScope)
        .background {
            DulcetTVTabFocusObserver() { isOnBar, directional in
                arrivalFocus.nativeFocusChanged(isOnBar: isOnBar, directional: directional)
#if DEBUG
                DulcetNativeTrace.arrival("bar=\(isOnBar) directional=\(directional) pending=\(arrivalFocus.pending)")
#endif
            }
        }
        .onChange(of: store.sectionOnBar) { _, destination in
#if DEBUG
            DulcetNativeTrace.arrival("destination=\(destination)")
#endif
            arrivalFocus.sectionChanged(to: destination)
        }
        .task(id: store.sectionOnBar) {
            for _ in 0..<100 where coverIsUp { try? await Task.sleep(for: .milliseconds(20)) }
            for _ in 0..<20 where drawn != nil && !arrivalFocus.barHoldsFocus {
                try? await Task.sleep(for: .milliseconds(20))
            }
            if !Task.isCancelled { drawn = store.sectionOnBar }
        }
        .onChange(of: arrivalFocus.wantsSectionFocus) { _, wants in
            // This scope's default belongs to Listen Now's first tile. Other sections own
            // their focus binding; resetting the whole tab scope can restore the old tab.
            if wants, store.selectedDestination == .listenNow { resetFocus(in: arrivalScope) }
        }
        // Foreground remote commands must work while a footer control or lyric has focus,
        // including when the paused audio session no longer receives the system media key.
        .onPlayPauseCommand { store.remotePlayPressed() }
        .environment(arrivalFocus)
        .fullScreenCover(isPresented: playerCovers, onDismiss: { coverIsUp = false }) {
            DulcetTVPlayerCover(store: store).onAppear { coverIsUp = true }
        }
    }

    private var playerCovers: Binding<Bool> {
        Binding(get: { store.playerCoversPage }, set: { if !$0 { store.leavePlayer() } })
    }
}

/// The player over the page a song was started from, as in Music on Apple TV. The remote's Back takes it
/// away, and the system gives focus back to what had it there.
private struct DulcetTVPlayerCover: View {
    let store: DulcetPresentationStore
    @State private var arrivalFocus = DulcetArrivalFocus()
    /// The UI tests wait on the player without touching the remote, and look for its controls afterwards.
    private var growsCalm: Bool {
#if DEBUG
        !ProcessInfo.processInfo.arguments.contains("-dulcet-debug-scrobble-delivery-marker") && !DulcetUIProofMarkers.isEnabled
            || ProcessInfo.processInfo.arguments.contains("-dulcet-debug-calm-player")
#else
        true
#endif
    }

    var body: some View {
        ZStack {
            Color.dulcetWindow.ignoresSafeArea()
            switch store.snapshot.state {
            case .nowPlayingPreparing:
                DulcetPlaybackPreparingView()
            case .nowPlayingFailed:
                DulcetPlaybackFailedView(failure: store.snapshot.playbackFailure, onControl: store.sendPlaybackControl)
            case .nowPlayingUnavailable:
                DulcetNothingPlayingView(store: store)
            default:
                // Also while it leaves, when the page behind is the one showing again.
                if let player = store.snapshot.nowPlaying {
                    DulcetNowPlayingView(player: player, growsCalm: growsCalm, onControl: store.sendPlaybackControl, onEdit: store.editQueue)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.now-playing.cover")
        .dulcetForeground(.primaryTextOnWindow)
        .onPlayPauseCommand { store.remotePlayPressed() }
        // What the root draws and asks lies under this.
        .dulcetPlaybackFeedback(store: store, drawsNotices: true)
        .dulcetLibraryNotices(store: store)
        .dulcetAccountAlerts(store: store)
        .dulcetPlaylistSheets(store: store)
        .modifier(DulcetJoinNotice(model: store.joining))
        .dulcetServiceHintSheet(store: store)
        .background {
            DulcetTVTabFocusObserver { isOnBar, directional in
                arrivalFocus.nativeFocusChanged(isOnBar: isOnBar, directional: directional)
            }
        }
        .environment(arrivalFocus)
    }
}

/// Holds remote focus inside a pushed page while it has no focusable control of its own
/// (loading, offline, or gone), so Menu pops the page instead of leaving the app from the bar.
/// Only where the system lost the focus: a person who presses Up for the bar gets there.
private struct DulcetTVPushedPageFocus: UIViewRepresentable {
    let isTop: Bool
    func makeUIView(context: Context) -> CatchView { CatchView(isTop: isTop) }
    func updateUIView(_ view: CatchView, context: Context) { view.update(isTop: isTop) }

    final class CatchView: UIView {
        private var isTop: Bool
        private var holding = false { didSet { isUserInteractionEnabled = holding } }

        init(isTop: Bool) {
            self.isTop = isTop
            super.init(frame: .zero)
            isUserInteractionEnabled = false
            NotificationCenter.default.addObserver(self, selector: #selector(focusMoved(_:)),
                name: UIFocusSystem.didUpdateNotification, object: nil)
        }
        required init?(coder: NSCoder) { nil }
        isolated deinit { NotificationCenter.default.removeObserver(self) }

        override var canBecomeFocused: Bool { holding && !bounds.isEmpty }
        override func didMoveToWindow() { super.didMoveToWindow(); if window == nil { holding = false } else if isTop { scheduleCatch() } }
        override func layoutSubviews() { super.layoutSubviews(); if isTop, !holding, !bounds.isEmpty { scheduleCatch() } }

        func update(isTop: Bool) {
            let becameTop = isTop && !self.isTop
            self.isTop = isTop
            if !isTop { holding = false } else if becameTop { scheduleCatch() }
        }

        override func shouldUpdateFocus(in context: UIFocusUpdateContext) -> Bool {
            if holding, context.previouslyFocusedView === self, context.focusHeading.isEmpty,
               let next = context.nextFocusedView, let pageView = page?.view, !next.isDescendant(of: pageView) {
                return false
            }
            return super.shouldUpdateFocus(in: context)
        }

        override func didUpdateFocus(in context: UIFocusUpdateContext, with coordinator: UIFocusAnimationCoordinator) {
            super.didUpdateFocus(in: context, with: coordinator)
            if context.nextFocusedView !== self { holding = false }
        }

        private var page: UIViewController? {
            var responder: UIResponder? = self
            while let next = responder, !(next is UIViewController) { responder = next.next }
            return responder as? UIViewController
        }

        private func scheduleCatch() {
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.catchIfOutsidePage(focused: UIFocusSystem.focusSystem(for: self)?.focusedItem as? UIView)
            }
        }

        @objc private func focusMoved(_ notification: Notification) {
            guard let update = notification.userInfo?[UIFocusSystem.focusUpdateContextUserInfoKey] as? UIFocusUpdateContext else { return }
            guard update.focusHeading.isEmpty else { holding = false; return }
            catchIfOutsidePage(focused: update.nextFocusedView)
        }

        private func catchIfOutsidePage(focused: UIView?) {
            guard isTop, let window, !bounds.isEmpty, let page, let pageView = page.view,
                  page.presentedViewController == nil, window.rootViewController?.presentedViewController == nil else { return }
            if let focused {
                guard focused.window === window else { return }
                guard !focused.isDescendant(of: pageView) else {
                    if focused !== self { holding = false }
                    return
                }
            }
            holding = true
            UIFocusSystem.focusSystem(for: self)?.requestFocusUpdate(to: self)
        }
    }
}

/// Tells whether the focus is on something in this view's own page, not in a menu over it, and of every press and touch of the
/// remote there.
struct DulcetTVRemoteWatch: UIViewRepresentable {
    let focusMoved: (_ isInside: Bool) -> Void
    let used: () -> Void
    func makeUIView(context: Context) -> Watcher { Watcher(self) }
    func updateUIView(_ view: Watcher, context: Context) { view.watch = self }

    final class Watcher: UIView {
        var watch: DulcetTVRemoteWatch
        private let uses = Uses()
        init(_ watch: DulcetTVRemoteWatch) {
            self.watch = watch
            super.init(frame: .zero)
            isUserInteractionEnabled = false
            uses.used = { [weak self] in self?.watch.used() }
            NotificationCenter.default.addObserver(self, selector: #selector(focusMoved(_:)), name: UIFocusSystem.didUpdateNotification, object: nil)
        }
        required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
        isolated deinit { NotificationCenter.default.removeObserver(self) }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            uses.view?.removeGestureRecognizer(uses)
            if window != nil { page?.view.addGestureRecognizer(uses) }
        }

        private var page: UIViewController? {
            var responder: UIResponder? = self
            while let next = responder, !(next is UIViewController) { responder = next.next }
            return responder as? UIViewController
        }

        @objc private func focusMoved(_ notification: Notification) {
            guard let update = notification.userInfo?[UIFocusSystem.focusUpdateContextUserInfoKey] as? UIFocusUpdateContext else { return }
            watch.focusMoved(page.flatMap { page in update.nextFocusedView.map { $0.isDescendant(of: page.view) } } ?? true)
        }
    }

    /// Sees each press and touch begin, and leaves it to whatever it is meant for.
    private final class Uses: UIGestureRecognizer {
        var used: () -> Void = {}
        init() {
            super.init(target: nil, action: nil)
            allowedPressTypes = [UIPress.PressType.upArrow, .downArrow, .leftArrow, .rightArrow, .select, .playPause].map { NSNumber(value: $0.rawValue) }
            cancelsTouchesInView = false
        }
        override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent) { used(); state = .failed }
        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) { used(); state = .failed }
    }
}

/// The system tab bar is UIKit-owned, so a SwiftUI FocusState on its label never reports focus.
/// Observe the public focus update and tab-bar ancestry; keep the native bar and its commands.
private struct DulcetTVTabFocusObserver: UIViewRepresentable {
    let changed: (Bool, Bool) -> Void
    func makeUIView(context: Context) -> Observer {
        let view = Observer(changed: changed)
        return view
    }
    func updateUIView(_ view: Observer, context: Context) {
        view.changed = changed
    }

    final class Observer: UIView {
        var changed: (Bool, Bool) -> Void
        init(changed: @escaping (Bool, Bool) -> Void) {
            self.changed = changed
            super.init(frame: .zero)
            isUserInteractionEnabled = false
            NotificationCenter.default.addObserver(self, selector: #selector(focusChanged(_:)),
                name: UIFocusSystem.didUpdateNotification, object: nil)
        }
        required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
        isolated deinit {
            NotificationCenter.default.removeObserver(self)
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if let item = UIFocusSystem.focusSystem(for: self)?.focusedItem as? UIView {
                report(item, heading: [])
            }
        }

        @objc private func focusChanged(_ notification: Notification) {
            guard let window,
                  let update = notification.userInfo?[UIFocusSystem.focusUpdateContextUserInfoKey] as? UIFocusUpdateContext,
                  update.nextFocusedView?.window === window || update.previouslyFocusedView?.window === window,
                  let next = update.nextFocusedView else { return }
            report(next, heading: update.focusHeading)
        }
        private func report(_ view: UIView, heading: UIFocusHeading) {
            var parent: UIView? = view
            var isTab = false
#if DEBUG
            var ancestry: [String] = []
#endif
            while let node = parent {
                if node is UITabBar || node.accessibilityIdentifier?.hasPrefix("dulcet.tab.") == true { isTab = true }
#if DEBUG
                ancestry.append(String(describing: type(of: node)) + ":" + (node.accessibilityIdentifier ?? ""))
#endif
                parent = node.superview
            }
#if DEBUG
            DulcetNativeTrace.arrival("heading=\(heading.rawValue) ancestry=\(ancestry.joined(separator: "/"))")
#endif
            changed(isTab, !heading.isEmpty)
        }
    }
}

#endif

#if os(iOS)
/// The iPhone and iPad shell.
///
/// A compact width -- every iPhone in portrait, and an iPad in a narrow multitasking window --
/// gets the platform's bottom tab bar. A regular width keeps the sidebar. The size class decides,
/// not the device, so an iPad window resized in Stage Manager or Split View behaves like a phone
/// rather than squeezing a sidebar into it.
///
/// Now Playing is never a place on either: the now-playing bar sits above the content and opens
/// the player over the whole window. The presentation lives here, above both shells, so a window
/// resized across the boundary keeps the same player and its interaction state.
private struct DulcetIOSShell: View {
    @Bindable var store: DulcetPresentationStore
    @Binding var songLink: DulcetSongLink?
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject var playerTransition: DulcetPlayerTransition
    /// The last place the person was, so a Now Playing destination arriving from elsewhere (the
    /// Show Now Playing command, a restored selection) opens the player over that place.
    @State private var lastPlace: DulcetSidebarDestination = .listenNow
    @Environment(\.dulcetOpenAccount) private var openAccount
    @State private var accountFollowsPlayer = false

    static let places: [DulcetSidebarDestination] = [.listenNow, .browse, .radio, .library, .search]

    private var compact: Bool { horizontalSizeClass == .compact }

    var body: some View {
        // A concrete container keeps the UIKit presenter alive when its shell child changes.
        // Group distributes the background to that child and tears it down at the boundary.
        ZStack {
            if #available(iOS 18.0, *) {
                DulcetCompactShell(store: store, lastTab: $lastPlace, onOpenPlayer: openPlayer)
            } else if compact {
                DulcetCompactShell(store: store, lastTab: $lastPlace, onOpenPlayer: openPlayer)
            } else {
                ZStack {
                    Color.dulcetWindow.ignoresSafeArea()
                    NavigationSplitView {
                        DulcetSidebar(store: store, destinations: store.destinations(Self.places))
                    } detail: {
                        DulcetDestinationStack(
                            store: store,
                            barPlacement: .floating,
                            onOpenPlayer: openPlayer
                        )
                    }
                    .navigationSplitViewStyle(.balanced)
                    .dulcetForeground(.primaryTextOnWindow)
                }
            }
        }
#if DEBUG
        .background {
            GeometryReader { geometry in
                Color.clear
                    .onAppear { recordShellGeometry(geometry.size) }
                    .onChange(of: geometry.size) { _, size in recordShellGeometry(size) }
                    .onChange(of: horizontalSizeClass) { _, _ in recordShellGeometry(geometry.size) }
            }
        }
#endif
        .environment(\.dulcetPlayerTransition, playerTransition)
        .background {
            DulcetPlayerPresenter(
                transition: playerTransition,
                content: {
                    AnyView(DulcetNowPlayingSheet(store: store, presentation: compact ? .sheet : .fullScreen, onClose: closePlayer)
                        .dulcetLibraryNotices(store: store)
                        .dulcetAccountAlerts(store: store, isActive: songLink == nil)
                        .dulcetPlaylistSheets(store: store, isActive: songLink == nil)
                        .dulcetSongLinkSheet($songLink, store: store, isActive: playerTransition.isPresented, onNavigate: closePlayer)
                        .dulcetServiceHintSheet(store: store, isActive: playerTransition.isPresented)
                        .environment(store)
                        .tint(.dulcetAccent)
                        // The account can only open once the player has gone.
                        .environment(\.dulcetOpenAccount, { accountFollowsPlayer = true; closePlayer() })
                        .environment(\.dulcetPlayerTransition, playerTransition)
                        // The player has a hosting controller of its own, which knows no scene: in there
                        // the app would always read as in the background.
                        .environment(\.scenePhase, scenePhase))
                },
                artworkImage: {
                    // The best size already decoded; the bar warms the player's size ahead.
                    store.snapshot.nowPlaying?.current.artwork.remoteReference.flatMap {
                        store.cachedArtwork($0, sizeBucket: .pixels1024)
                    }
                }
            )
        }
        .onChange(of: playerTransition.isPresented) { _, covers in
            store.librarySession?.pagesCovered(covers)
            if !covers, accountFollowsPlayer { openAccount() }
            accountFollowsPlayer = false
        }
        // The player carries its own while it is up; this one speaks for the shell under it.
        .dulcetPlaybackFeedback(store: store, isActive: !playerTransition.isPresented)
        .onAppear { DulcetPlayerFrameProbe.startIfRequested(); absorbNowPlayingDestination() }
        .onChange(of: store.selectedDestination) { _, _ in absorbNowPlayingDestination() }
        .background {
            DulcetKeyboardShortcuts(store: store, onShowNowPlaying: openPlayer)
        }
    }

    private func recordShellGeometry(_ size: CGSize) {
        DulcetUIProofMarkers.record("SHELL|width=\(size.width)|height=\(size.height)|compact=\(compact)")
    }

    private func openPlayer() { playerTransition.open() }
    private func closePlayer() { playerTransition.close() }

    private func absorbNowPlayingDestination() {
        let destination = store.selectedDestination
        if destination == .settings && compact && store.destinations(Self.places).count > 5 { return }
        if store.destinations(Self.places).contains(destination) {
            lastPlace = destination
        } else if destination == .nowPlaying {
            // Back to the place the person was, as they left it: an album that was open stays
            // open under the player.
            store.navigate(to: lastPlace)
            openPlayer()
        }
    }
}

/// The hardware-keyboard shortcuts of an iPad: Space plays and pauses (away from Search and
/// Connection, whose text fields own it), Command-arrows skip,
/// Command-F puts the cursor in Search, Command-L opens the player. Holding Command lists them.
///
/// They are shortcut buttons in the shell's own view hierarchy rather than the scene's
/// `commands`. MEASURED on an iPadOS 26.5 simulator: the same buttons declared as scene commands
/// never fired from an XCUITest hardware key press -- not Space, not Command-F, not even with
/// every disabled state removed -- while these are part of the responder chain the key press
/// reaches. Each is drawn at zero size and hidden from accessibility: it exists for its shortcut.
private struct DulcetKeyboardShortcuts: View {
    @Bindable var store: DulcetPresentationStore
    let onShowNowPlaying: () -> Void
    /// Space belongs to text entry on a surface that has a text field. A key shortcut is matched
    /// alongside text input, so Space typed into Search also paused or resumed playback --
    /// OBSERVED in the iPad keyboard proof: the field read "Thirty One" and playback had resumed.
    /// Decided by the surface rather than by tracking which field is being edited, so there is no
    /// editing state that can be left stale by a field leaving the screen.
    private var spaceBelongsToText: Bool {
        store.selectedDestination == .search || store.selectedDestination == .settings
    }

    var body: some View {
        let state = DulcetPlaybackMenuState(nowPlaying: store.snapshot.nowPlaying)
        ZStack {
            shortcut(state.nowPlaying?.isPlaying == true ? DulcetStrings.pause : DulcetStrings.play,
                     key: .space, modifiers: [], enabled: !spaceBelongsToText && state.isEnabled(.playPause)) {
                perform(.playPause, in: state)
            }
            shortcut(DulcetStrings.next, key: .rightArrow, modifiers: .command,
                     enabled: state.isEnabled(.next)) {
                perform(.next, in: state)
            }
            shortcut(DulcetStrings.previous, key: .leftArrow, modifiers: .command,
                     enabled: state.isEnabled(.previous)) {
                perform(.previous, in: state)
            }
            shortcut(DulcetStrings.menuSearch, key: "f", modifiers: .command, enabled: true) {
                store.focusSearch()
            }
            shortcut(DulcetStrings.menuShowNowPlaying, key: "l", modifiers: .command,
                     enabled: store.showsNowPlayingBar) {
                onShowNowPlaying()
            }
        }
        .frame(width: 0, height: 0)
        .opacity(0)
        .accessibilityHidden(true)
    }

    private func shortcut(
        _ title: String,
        key: KeyEquivalent,
        modifiers: EventModifiers,
        enabled: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(title, action: action)
            .keyboardShortcut(key, modifiers: modifiers)
            .disabled(!enabled)
    }

    private func perform(_ command: DulcetPlaybackMenuCommand, in state: DulcetPlaybackMenuState) {
        guard let intent = state.action(for: command) else { return }
        store.sendPlaybackControl(intent)
    }
}

/// The system's iPad sidebar is as wide at every text size. At the largest one "Search" and a chosen
/// "Library" no longer fit its line and broke inside the word, so the sidebar stops one size below.
/// SwiftUI takes only the name and symbol of a tab's label, so the limit goes on the system's list,
/// which is a new one each time the sidebar opens.
@available(iOS 18.0, *)
private struct DulcetSidebarTextLimit: View {
    @Environment(\.tabBarPlacement) private var placement

    var body: some View {
        if placement == .sidebar { DulcetSidebarTextLimitView() }
    }
}

private struct DulcetSidebarTextLimitView: UIViewRepresentable {
    func makeUIView(context: Context) -> LimitView { LimitView() }
    func updateUIView(_ view: LimitView, context: Context) {}

    final class LimitView: UIView {
        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard window != nil else { return }
            limitSidebar()
            // The list can arrive with the page or just after it.
            DispatchQueue.main.async { [weak self] in self?.limitSidebar() }
        }

        private func limitSidebar() {
            var responder: UIResponder? = self
            while let current = responder, !(current is UITabBarController) { responder = current.next }
            guard let tabs = responder as? UITabBarController else { return }
            limitLists(in: tabs.view, outside: tabs.selectedViewController?.view)
        }

        private func limitLists(in view: UIView, outside page: UIView?) {
            guard view !== page else { return }
            guard let list = view as? UICollectionView else {
                view.subviews.forEach { limitLists(in: $0, outside: page) }
                return
            }
            guard list.maximumContentSizeCategory != .accessibilityExtraExtraLarge else { return }
            list.maximumContentSizeCategory = .accessibilityExtraExtraLarge
            list.collectionViewLayout.invalidateLayout()
        }
    }
}

/// Tells the store whether the sidebar is open. Only a tab's page can read where its tab bar is.
@available(iOS 18.0, *)
private struct DulcetTabSidebarProbe: ViewModifier {
    @Environment(\.tabBarPlacement) private var placement
    let store: DulcetPresentationStore

    func body(content: Content) -> some View {
        content
            .background { DulcetSidebarTextLimit() }
            .onChange(of: placement, initial: true) { before, placement in
                // A page the sidebar has only just drawn still reads the bar's old place (OBSERVED on iPadOS 27.0:
                // the opened sidebar lost both libraries again). Only a page that saw it open can say it folded.
                if placement == .sidebar {
                    store.sidebarBeganListingLibrary(true)
                } else if placement != nil, before == .sidebar {
                    store.sidebarBeganListingLibrary(false)
                }
            }
    }
}

/// Reads the playlists and pins the iPad's sidebar lists, and answers what its rows ask.
private struct DulcetTabSidebarLibrary: ViewModifier {
    let store: DulcetPresentationStore
    let isRegular: Bool
    let playlists: DulcetLibraryWindowModel
    let serverPlaylists: DulcetLibraryWindowModel
    let pinned: DulcetLibraryWindowModel

    private struct Source: Hashable {
        var isRegular: Bool
        var generation: Int?
        var pins: Int?
    }

    private var savedPlaylists: [DulcetReaderRoute: DulcetReaderRoute] {
        DulcetMacSidebarContent(playlists: playlists.window?.items ?? [], serverPlaylists: serverPlaylists.window?.items ?? []).savedPlaylists
    }

    func body(content: Content) -> some View {
        content
            .onChange(of: Source(isRegular: isRegular, generation: store.librarySession?.readerGeneration,
                                 pins: store.librarySession?.libraryDepthRevision), initial: true) { _, _ in read() }
            .onChange(of: savedPlaylists) { before, now in
                if store.sidebarListsLibrary { store.leaveDeletedPlaylist(before: before, now: now) }
            }
            .onChange(of: isRegular) { _, isRegular in
                if !isRegular { store.sidebarBeganListingLibrary(false) }
            }
            .modifier(DulcetMacPlaylistDialogs(store: store))
    }

    private func read() {
        pinned.close()
        guard let session = store.librarySession else {
            playlists.close()
            serverPlaylists.close()
            return
        }
        // Without a sidebar too: Library's tab says how many shared playlists are new.
        playlists.open(in: session)
        guard isRegular else { return serverPlaylists.close() }
        serverPlaylists.open(in: session)
        if !session.libraryDepth.pins.isEmpty { pinned.open(in: session) }
    }
}

/// Native tab chrome owns the accessory and adapts to a sidebar on iPad.
private struct DulcetCompactShell: View {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Bindable var store: DulcetPresentationStore
    @Binding var lastTab: DulcetSidebarDestination
    let onOpenPlayer: () -> Void
    @State private var allowsTabMinimization = false
    @State private var searchPresented = false
    @State private var searchFieldEcho: String?
    @State private var reshowGeneration = 0
    /// Set when a regular-width submission ends presentation, until the field is presented again.
    @State private var retainsSubmittedSearch = false
    @FocusState private var searchFieldFocused: Bool
    @State private var sidebarPlaylists = DulcetLibraryWindowModel(query: .playlistsIn(.myLibrary))
    @State private var sidebarServerPlaylists = DulcetLibraryWindowModel(query: .playlistsIn(.server))
    @State private var sidebarPinned = DulcetLibraryWindowModel(query: .pinned)
    @State private var chosenEntry: DulcetMacSidebarEntry.ID?
    private var places: [DulcetSidebarDestination] { store.destinations(DulcetIOSShell.places) }
    // The system's compact bottom search field and player accessory overlap Search content
    // at accessibility sizes. The in-page field gets its own space above the results.
    private var usesInlineSearch: Bool {
        horizontalSizeClass == .compact && dynamicTypeSize.isAccessibilitySize
    }

    var body: some View {
        if #available(iOS 26.1, *) {
            // Home and New open at the top. Let the tab bar follow their scroll views from the
            // outset, so the first flick needn't also reconfigure the tab bar and player.
            let home = [.listenNow, .browse, .radio].contains(store.selectedDestination) && store.readerPath.isEmpty
            modernTabs
                .tabViewStyle(.sidebarAdaptable)
                .modifier(DulcetTabSidebarLibrary(store: store, isRegular: horizontalSizeClass == .regular,
                                                  playlists: sidebarPlaylists, serverPlaylists: sidebarServerPlaylists,
                                                  pinned: sidebarPinned))
                .tabViewSearchActivation(horizontalSizeClass == .compact && !usesInlineSearch ? .searchTabSelection : .automatic)
                .tabViewBottomAccessory(isEnabled: store.showsNowPlayingBar) {
                    DulcetNowPlayingBar(store: store, onOpen: onOpenPlayer)
                        .dulcetQueueDropTarget(store: store, cornerRadius: 12)
                }
                .tabBarMinimizeBehavior(home || allowsTabMinimization ? .onScrollDown : .never)
                .environment(\.dulcetUserScrollAwayFromTop, { away in
                    if !home { allowsTabMinimization = away }
                })
                .onChange(of: store.readerPath) { _, _ in allowsTabMinimization = false }
                .onChange(of: store.selectedDestination) { _, _ in allowsTabMinimization = false }
        } else if #available(iOS 18.0, *) {
            modernTabs
                .tabViewStyle(.sidebarAdaptable)
                .modifier(DulcetTabSidebarLibrary(store: store, isRegular: horizontalSizeClass == .regular,
                                                  playlists: sidebarPlaylists, serverPlaylists: sidebarServerPlaylists,
                                                  pinned: sidebarPinned))
        } else {
            TabView(selection: tabSelection) {
                ForEach(places) { destination in
                    tabPage(destination, systemAccessory: false)
                        .tabItem { tabLabel(destination) }
                        .badge(destination == .library ? newPlaylists : 0)
                        .tag(destination)
                }
            }
            .modifier(DulcetTabSidebarLibrary(store: store, isRegular: false, playlists: sidebarPlaylists,
                                              serverPlaylists: sidebarServerPlaylists, pinned: sidebarPinned))
        }
    }

    @available(iOS 18.0, *)
    private var modernTabs: some View {
        let sidebar = sidebarContent
        return TabView(selection: sidebarSelection(in: sidebar)) {
            ForEach(places.filter { $0 != .search && $0 != .library }) { destination in
                Tab(value: Self.place(destination)) {
                    tabPage(destination, systemAccessory: hasSystemAccessory)
                        .modifier(DulcetTabSidebarProbe(store: store))
                } label: { tabLabel(destination) }
            }
            // Folded into the tab bar, Library is a page that lists its own; the open sidebar lists them instead.
            // Its default visibility in the sidebar would take it from the tab bar too (OBSERVED on iPadOS 27.0),
            // and .hidden, even of false, takes the identifiers off an iPhone's tab buttons (OBSERVED on iOS 27).
            if horizontalSizeClass == .regular {
                libraryTab.hidden(store.sidebarListsLibrary)
            } else {
                libraryTab
            }
            if listsLibrary {
                let lit = store.sidebarRow.flatMap { sidebar.entry(for: $0, chosen: chosenEntry) }
                ForEach(sidebar.sections.filter { $0.id != .places }) { section in
                    TabSection {
                        // A tab's label takes no arrow, so a folder opens as its page and lists nothing here.
                        ForEach(section.listedEntries(folded: sidebar.folded, keeping: lit)) { sidebarTab($0) }
                    } header: {
                        if let title = section.title { Text(title) }
                    }
                    .tabPlacement(.sidebarOnly)
                    // With only its rows hidden, the folded bar shows the section as a tab beside Library (OBSERVED on iPadOS 27).
                    .hidden(!store.sidebarListsLibrary)
                    .sectionActions {
                        if store.offersNewPlaylist(in: section.id.library) {
                            Button(DulcetStrings.playlistNew, systemImage: "plus") { store.playlistDialogs.namesNewIn = section.id.library }
                                .accessibilityIdentifier(section.id.library.newPlaylistIdentifier)
                        }
                        // A tab's label takes no button, so the arrow of its Playlists row is an action here.
                        if let row = section.entries.first(where: { $0.list?.entries.isEmpty == false }), let list = row.list {
                            let isFolded = store.foldedLists.contains(list.id)
                            Button(isFolded ? DulcetStrings.unfold(row.title) : DulcetStrings.fold(row.title),
                                   systemImage: isFolded ? "chevron.right" : "chevron.down") { store.fold(list.id, !isFolded) }
                                .accessibilityIdentifier("dulcet.sidebar.fold.\(list.id.name)")
                        }
                    }
                }
            }
            Tab(value: Self.place(.search), role: usesInlineSearch ? nil : .search) {
                if usesInlineSearch {
                    tabPage(.search, systemAccessory: hasSystemAccessory)
                } else {
                    tabPage(.search, systemAccessory: hasSystemAccessory)
                        .modifier(DulcetTabSidebarProbe(store: store))
                        // The search field belongs to this stack. A searchable ancestor
                        // also installs an inactive field on restored content tabs.
                        // Left to the system, a wide page folds the field into a magnifying glass at the edge of the bar.
                        .searchable(text: searchText, isPresented: $searchPresented,
                            placement: horizontalSizeClass == .regular ? .navigationBarDrawer(displayMode: .always) : .automatic,
                            prompt: DulcetStrings.searchPrompt)
                        .textInputAutocapitalization(.never)
                        .searchFocused($searchFieldFocused)
                        .searchPresentationToolbarBehavior(horizontalSizeClass == .regular ? .avoidHidingContent : .automatic)
                }
            } label: { tabLabel(.search) }
        }
#if DEBUG
        .onChange(of: store.searchQuery) { _, query in
            if !query.isEmpty { DulcetSearchAnimationCensus.recordIfRequested() }
        }
#endif
        .onSubmit(of: .search) {
            guard !usesInlineSearch else { return }
#if DEBUG
            DulcetSearchAnimationCensus.recordIfRequested(submitted: true)
#endif
            store.finishTypingSearch()
            // Submission ends text input, while the search interface keeps its results.
            // Match the fallback field's explicit resignation with the native search API.
            searchFieldFocused = false
            // Automatic activation keeps the regular-width Search tab selected when
            // editing ends. Restore its navigation without discarding the results:
            // ending presentation also clears the native field's text, which searchText
            // declines while the submitted query is retained.
            if horizontalSizeClass == .regular {
                retainsSubmittedSearch = true
                searchPresented = false
            }
        }
        .onChange(of: searchPresented) { _, presented in
            if presented { retainsSubmittedSearch = false }
        }
        // A result was used: the keyboard gives way to the mini player or the page it opened,
        // while the query and the results stay.
        .onChange(of: store.searchKeyboardDismissals) { _, _ in searchFieldFocused = false }
        .onChange(of: store.selectedDestination) { _, destination in
            // Native Search dismissal can restore a content tab before its field's
            // binding updates. Never carry active search into that restored page.
            if destination != .search {
                retainsSubmittedSearch = false
                searchFieldFocused = false
                searchPresented = false
            }
        }
        .onChange(of: leftSearch) { _, left in
            if !left { reshowQuery() }
        }
        .onChange(of: store.searchFocusRequested) { _, requested in
            if requested && !usesInlineSearch {
                searchPresented = true
                searchFieldFocused = true
                store.searchFocusRequestHandled()
            }
        }
        .environment(\.dulcetShellSearchField, !usesInlineSearch)
    }

    /// Whether the person has stepped away from Search's results: another tab is showing, or a
    /// result's page sits on Search's stack. Native search ends its presentation then, and the
    /// system's dismissal writes an empty string into the field.
    private var leftSearch: Bool {
        store.selectedDestination != .search || !store.readerPath(for: .search).isEmpty
    }

    /// The native field's text. After a regular-width submission ends presentation, the
    /// system's dismissal writes an empty string; the submitted query and its results stay,
    /// as they do on compact width, and the field keeps showing that query. Leaving Search --
    /// another tab, or a result's page pushed on Search -- likewise keeps the query and its
    /// results, as Apple Music does, so Back and a return to the tab find them. A clear or
    /// Cancel made on Search's results still empties it.
    private var searchText: Binding<String> {
        Binding(
            get: { searchFieldEcho ?? store.searchQuery },
            set: { text in
                // The field reporting the echo's own empty text back is not an edit.
                if let echo = searchFieldEcho, text == echo { return }
                if text.isEmpty, !store.searchQuery.isEmpty,
                   (retainsSubmittedSearch && !searchPresented) || leftSearch {
                    // The field has already emptied itself, and SwiftUI writes a value back only
                    // when the binding changes. Show it empty for one update, then the query.
                    searchFieldEcho = ""
                    DispatchQueue.main.async { searchFieldEcho = nil }
                    return
                }
                let staysOpen = text.isEmpty && !store.searchQuery.isEmpty && searchFieldFocused && horizontalSizeClass == .regular
                store.searchQuery = text
                // OBSERVED on iPadOS 27: the field's clear button also closes the keyboard, where the next words are typed.
                if staysOpen { Task { @MainActor in if store.searchQuery.isEmpty, !leftSearch { searchFieldFocused = true } } }
            }
        )
    }

    /// Puts the query back into the native field once Search's results show again. The field
    /// emptied itself when the person left, and the echo in `searchText` lands while a pushed
    /// page or another tab covers the bar: OBSERVED on iOS 27, Back to the results and a return
    /// to the tab both showed the placeholder above results for the query. Wait out the pop or
    /// tab transition, so the bar is attached again, then change the binding's value twice.
    /// Writing the text after Back focused the field: OBSERVED on an iPhone with iOS 26, the
    /// keyboard rose over the results, where Apple Music keeps it down. Only the text comes back,
    /// so a focus the write raised is resigned, as submission does; presentation, which keeps
    /// the query, is left alone.
    private func reshowQuery() {
        guard !usesInlineSearch else { return }
        reshowGeneration &+= 1
        let generation = reshowGeneration
        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(450))
            guard generation == reshowGeneration, !leftSearch, !store.searchQuery.isEmpty else { return }
            let focusedBefore = searchFieldFocused
            searchFieldEcho = ""
            try? await Task.sleep(for: .milliseconds(50))
            guard generation == reshowGeneration else { return }
            searchFieldEcho = nil
            guard !focusedBefore else { return }
            for _ in 0..<6 {
                try? await Task.sleep(for: .milliseconds(50))
                guard generation == reshowGeneration else { return }
                if searchFieldFocused { searchFieldFocused = false; return }
            }
        }
    }

    // MARK: The iPad's sidebar

    /// Whether the open sidebar lists Library's pages, as the Mac's does and Music's.
    private var listsLibrary: Bool { horizontalSizeClass == .regular && store.readerOwnsLibrary }

    private var sidebarContent: DulcetMacSidebarContent {
        listsLibrary
            ? DulcetMacSidebarContent(store: store, playlists: sidebarPlaylists.window?.items ?? [], folders: sidebarPlaylists.window?.playlistFolders,
                                      serverPlaylists: sidebarServerPlaylists.window?.items ?? [],
                                      pinned: sidebarPinned.window?.items ?? [])
            : DulcetMacSidebarContent(hasLibrary: false)
    }

    private static func place(_ destination: DulcetSidebarDestination) -> DulcetMacSidebarEntry.ID {
        .init(section: .places, row: .destination(destination))
    }

    @available(iOS 18.0, *)
    private var libraryTab: some TabContent<DulcetMacSidebarEntry.ID> {
        Tab(value: Self.place(.library)) {
            Group {
                if store.libraryRow == nil {
                    tabPage(.library, systemAccessory: hasSystemAccessory)
                } else {
                    Color.dulcetWindow.ignoresSafeArea()
                }
            }
            .modifier(DulcetTabSidebarProbe(store: store))
        } label: { tabLabel(.library) }
        .badge(newPlaylists)
    }

    /// Playlists shared with the person that they haven't opened, on Library's tab of a phone.
    private var newPlaylists: Int {
        horizontalSizeClass == .compact ? (sidebarPlaylists.window?.items ?? []).filter(\.standing.isNew).count : 0
    }

    /// One of Library's pages. Only the page showing is there: the others would all draw the one path.
    @available(iOS 18.0, *)
    private func sidebarTab(_ entry: DulcetMacSidebarEntry) -> some TabContent<DulcetMacSidebarEntry.ID> {
        Tab(value: entry.id) {
            Group {
                if store.sidebarRow == entry.id.row {
                    tabPage(.library, systemAccessory: hasSystemAccessory)
                } else {
                    Color.dulcetWindow.ignoresSafeArea()
                }
            }
            .modifier(DulcetTabSidebarProbe(store: store))
        } label: {
            Label(entry.title, systemImage: entry.item?.kind == .playlist ? entry.item?.standing.isSmart == true ? "gearshape" : "music.note.list" : entry.symbol)
                .accessibilityIdentifier(entry.identifier)
        }
        .badge(entry.list == nil ? store.libraryCount(of: entry.id.row) ?? 0 : 0)
        .tabPlacement(.sidebarOnly)
        // Folded, the bar would show the last one chosen beside Library (OBSERVED on iPadOS 27.0).
        .hidden(!store.sidebarListsLibrary)
        .dropDestination(for: DulcetQueueDragItem.self) { items in
            guard let playlist = entry.item, playlist.kind == .playlist else { return }
            DulcetQueueDragRegistry.drop(items, onto: playlist, store: store)
        }
        .contextMenu {
            if let item = entry.item { DulcetMacSidebarItemMenu(item: item).environment(store) }
        }
    }

    private func sidebarSelection(in sidebar: DulcetMacSidebarContent) -> Binding<DulcetMacSidebarEntry.ID> {
        Binding(
            get: {
                if tabSelection.wrappedValue == .library, let row = store.sidebarRow,
                   let entry = sidebar.entry(for: row, chosen: chosenEntry) { return entry }
                return Self.place(tabSelection.wrappedValue)
            },
            set: { entry in
                chosenEntry = entry
                switch entry.row {
                case let .destination(destination): tabSelection.wrappedValue = destination
                case let .page(route):
                    lastTab = .library
                    store.openLibraryRow(route)
                }
            }
        )
    }

    private var hasSystemAccessory: Bool { if #available(iOS 26.1, *) { true } else { false } }

    private func tabPage(_ destination: DulcetSidebarDestination, systemAccessory: Bool) -> some View {
        DulcetDestinationStack(store: store, tab: destination,
            barPlacement: systemAccessory ? nil : .floating, onOpenPlayer: onOpenPlayer)
    }

    private func tabLabel(_ destination: DulcetSidebarDestination) -> some View {
        Label(destination.windowTitle, systemImage: destination.symbolName)
            .accessibilityIdentifier("dulcet.tab.\(destination.rawValue)")
    }

    private var tabSelection: Binding<DulcetSidebarDestination> {
        Binding(
            get: {
                let destination = store.selectedDestination
                return places.contains(destination) ? destination : lastTab
            },
            set: { destination in
                lastTab = destination
                // Each tab comes back as it was left, and choosing the tab already showing
                // returns it to its root, as tab bars do: for Library that is the grid, out of
                // whichever album or artist was open.
                store.navigate(to: destination)
            }
        )
    }
}

#endif

#if !os(tvOS)
/// One navigation stack showing a destination, with library pages pushed onto it.
///
/// In a tab, `tab` names the destination this stack belongs to. Listen Now, Library and Browse
/// push reader pages, and so does Search, whose store keeps its pages (`searchKeepsPages`): a result opens inside Search and Back returns to the same results. Each destination's
/// stack is kept by the store (`readerPath(for:)`, or `libraryPath` without the reader), which
/// outlives the stack: a tab switched away from and back, or a split view's detail rebuilt for
/// another destination, shows the pages it was left on.
struct DulcetDestinationStack: View {
    // A split-view column keeps navigation state while its destination changes. Both the reader
    // and snapshot stacks use one element type so SwiftUI can compare their paths safely.
    private typealias StackRoute = DulcetStackRoute
    @Bindable var store: DulcetPresentationStore
    var tab: DulcetSidebarDestination?
    /// Where this stack shows the now-playing bar, if it shows one. It is applied to the root and
    /// to every pushed page, inside the stack: OBSERVED on an iPad, a stack that is a split
    /// view's detail is adopted into the column's own navigation, and a bar applied around the
    /// stack drew on the root but vanished once an album was pushed.
    var barPlacement: DulcetNowPlayingBarPlacement.Placement?
    /// The Mac's detail column opens its player from here rather than from a closure passed in:
    /// a capturing closure makes this view differ on every pass of the root view, and redrawing
    /// the stack dropped a page pushed in Everywhere's nested stack as soon as it appeared
    /// (OBSERVED in the Mac Discover proof).
    var onOpenPlayer: () -> Void = {}
    /// The last library surface this tab drew, kept while another tab is showing. The snapshot
    /// describes one destination at a time, so without it the Library tab would draw nothing
    /// while hidden and rebuild its grid -- scrolled back to the top -- on every return.
    @State private var retainedLibrary: DulcetSnapshot?
    /// Where Listen Now's tiles register their artwork, so the album or playlist a tile opens
    /// grows out of it and shrinks back into it.
    @Namespace private var zoom
    @State private var listenNowShown: [DulcetListenNowShelf: [DulcetReaderItem]] = [:]
    private struct ReaderContext: Hashable {
        var destination: DulcetSidebarDestination
        var generation: Int
        var enabled: Bool
        var row: DulcetReaderRoute?
    }
    private typealias ReaderPresentation = DulcetReaderStackPresentation<DulcetReaderRoute, ReaderContext>
    @State private var readerPresentation = ReaderPresentation()

    private var readerRequest: ReaderPresentation.Request {
        .init(context: .init(destination: destination, generation: store.librarySession?.readerGeneration ?? 0,
                             enabled: usesReaderStack, row: sidebarRow),
              path: usesReaderStack ? Array(store.readerPath(for: destination).dropFirst(sidebarRow == nil ? 0 : 1)) : [])
    }

    /// The Library row the sidebar has lit, where the sidebar lists Library's pages. The row's page is
    /// the stack's root, not a page pushed on one, so it has no Back.
    private var sidebarRow: DulcetReaderRoute? { destination == .library ? store.libraryRow : nil }

    private var destination: DulcetSidebarDestination { tab ?? coveredPlace ?? store.selectedDestination }
    private var showing: Bool { coveredPlace == nil && tab.map { $0 == store.selectedDestination } ?? true }

    /// The place the Mac's player was opened over. Its pages stay under the player, so that closing it finds
    /// them as they were left.
    private var coveredPlace: DulcetSidebarDestination? {
#if os(macOS)
        guard tab == nil, store.playerCoversPlace, store.readerOwnsLibrary, let place = store.placeBehindPlayer,
              [.listenNow, .library, .browse, .radio].contains(place) else { return nil }
        return place
#else
        nil
#endif
    }

    private var showsLibraryPages: Bool { [.listenNow, .library, .browse, .radio].contains(destination) }

    /// Whether the reader draws this destination's root.
    private var usesReader: Bool { showsLibraryPages && store.readerOwnsLibrary }

    /// Whether this stack's path is the store's reader stack for its destination: the reader's
    /// own destinations, and Search where it keeps the pages its results open. Search's root is
    /// still its surface, never a reader collection.
    private var usesReaderStack: Bool {
        usesReader || (destination == .search && store.searchKeepsPages && store.readerOwnsLibrary)
    }

    /// Whether the stack shows its root, with no page pushed on it.
    private var showsRoot: Bool {
        if usesReader { return store.readerPath.count <= (sidebarRow == nil ? 0 : 1) }
        if usesReaderStack { return store.readerPath(for: destination).isEmpty }
        return libraryPath.wrappedValue.isEmpty
    }

    /// The Library page puts its own button before the account's, which only the page that draws both can do.
    private var rootDrawsAccount: Bool {
#if os(iOS)
        usesReader && sidebarRow == nil && destination == .library && store.myLibraryAvailable
#else
        false
#endif
    }

    var body: some View {
        // One concrete root and one destination registration survive reader/snapshot changes.
        // Group distributes a registration into its changing children; a split column or a
        // retained tab must keep the navigation owner even while those children change.
        NavigationStack(path: usesReaderStack ? readerPath : snapshotPath) {
            ZStack {
#if os(macOS)
                if store.readerOwnsLibrary {
                    DulcetMacStandingPages(shown: showing && usesReader && DulcetMacStandingPages.keeps(destination) ? destination : nil) { items in
                        if items != listenNowShown { listenNowShown = items }
                    }
                    // Another account's pages are its own.
                    .id(store.librarySession?.readerGeneration)
                }
#endif
                if let sidebarRow {
                    DulcetReaderRouteView(route: sidebarRow)
                        .environment(\.dulcetReaderPage, sidebarRow)
                        .id(sidebarRow)
                } else if usesReader {
#if os(macOS)
                    if DulcetMacStandingPages.keeps(destination) {
                        Color.clear.allowsHitTesting(false).accessibilityHidden(true)
                            .dulcetNavigationTitle(destination.windowTitle).dulcetMacTitleHeadsPage()
                    }
                    else if destination == .radio { DulcetRadioView() }
                    else { DulcetReaderCollectionRoot(destination: destination) }
#else
                    if destination == .listenNow {
                        DulcetListenNowView()
                            .onPreferenceChange(DulcetListenNowShelfItems.self) { items in
                                if items != listenNowShown { listenNowShown = items }
                            }
                    }
                    else if destination == .radio { DulcetRadioView() }
                    else { DulcetReaderCollectionRoot(destination: destination) }
#endif
                } else if let displayed = displayedSnapshot {
                    DulcetStateSurface(store: store, libraryAsStackRoot: true,
                                       snapshotOverride: showing ? nil : displayed)
                } else {
                    Color.dulcetWindow.ignoresSafeArea()
                }
            }
            .modifier(DulcetAccountToolbar(isEnabled: showsRoot && !rootDrawsAccount))
#if os(macOS)
            .modifier(DulcetMacShowsPageBar(isShown: showing))
            .modifier(DulcetMacPlayerWindowButtons(store: store, isShown: showing))
            .modifier(underPlayer(isOnTop: showsRoot))
#endif
            // Also without an account: a bar whose title changes its kind while it is up leaves the title small.
            .modifier(DulcetRootTitle(isEnabled: showsLibraryPages))
            .allowsHitTesting(showing || coveredPlace != nil)
            .modifier(bar(drawsNotices: showing && showsRoot))
            .navigationDestination(for: StackRoute.self) { path in
                stackPage(path)
            }
        }
        .environment(\.dulcetZoom, zoom)
        // The split detail keeps its navigation owner when a destination changes. Recreating
        // it with an already-pushed path causes SwiftUI to write its initial [] over that push.
        .onAppear(perform: retainLibrary)
        .background {
            // A view of its own reads the snapshot: read here, every change of songs drew the whole stack again.
            if destination == .library, !usesReader { DulcetSnapshotWatch(store: store, changed: retainLibrary) }
        }
        .onChange(of: readerRequest, initial: true) { _, request in
            store.navigationBindingReceipt("DulcetDestinationStack.request[\(destination)]",
                oldPath: String(describing: readerPresentation.path), newPath: String(describing: request.path),
                outcome: "request;context=\(request.context)")
            readerPresentation.request(request)
        }
        .task(id: readerPresentation.pendingReplay) {
            guard let request = readerPresentation.pendingReplay else { return }
            // The initial reset must first become an actual empty displayed path. Reapply
            // after this UI update, with no timer and no replay across an account change.
            await Task.yield()
            guard !Task.isCancelled, readerRequest == request else { return }
            store.navigationBindingReceipt("DulcetDestinationStack.replay", oldPath: String(describing: readerPresentation.path),
                                           newPath: String(describing: request.path), outcome: "reapply-unpresented-route")
            readerPresentation.replay(request)
        }
    }

#if os(macOS)
    /// The player lies on the page itself: drawn over the stack, it was under the pages pushed on it.
    private func underPlayer(isOnTop: Bool) -> some ViewModifier {
        DulcetMacUnderPlayer(isCovered: coveredPlace != nil, player: coveredPlace != nil && isOnTop
            ? AnyView(DulcetStateSurface(store: store, libraryAsStackRoot: true)
                .modifier(DulcetMacPlayerWindowButtons(store: store, isShown: true)))
            : nil)
    }
#endif

    private var readerPath: Binding<[StackRoute]> {
        let stackDestination = destination
        let stackRow = sidebarRow
        return Binding(
            get: {
                readerPresentation.displayedPath(for: readerRequest, showsAnyContextAtOnce: store.sidebarListsLibrary)
                    .map(StackRoute.reader)
            },
            set: { path in
                // A departing Library stack must not pop the page after Search takes its place.
                store.navigationBindingReceipt("DulcetDestinationStack.readerPath[\(stackDestination)]", oldPath: String(describing: store.readerPath(for: stackDestination)), newPath: String(describing: path), outcome: store.selectedDestination == stackDestination ? "received" : "guard-dropped:destination")
                guard store.selectedDestination == stackDestination, sidebarRow == stackRow else { return }
                let routes: [DulcetReaderRoute] = path.compactMap { if case let .reader(route) = $0 { route } else { nil } }
                guard routes.count == path.count else {
                    store.navigationBindingReceipt("DulcetDestinationStack.readerPath", oldPath: String(describing: store.readerPath), newPath: String(describing: path), outcome: "guard-dropped:route-type")
                    return
                }
                let accepted = readerPresentation.wrote(routes)
                store.navigationBindingReceipt("DulcetDestinationStack.wrote[\(stackDestination)]",
                    oldPath: String(describing: readerPresentation.request?.path), newPath: String(describing: routes),
                    outcome: "accepted=\(accepted);presented=\(readerPresentation.presentedRoutes);replay=\(String(describing: readerPresentation.pendingReplay))")
                store.receiveReaderPathFromStack(to: (stackRow.map { [$0] } ?? []) + routes,
                                                 presentedRoutes: readerPresentation.presentedRoutes)
            }
        )
    }

    /// The common route type is rendered completely by the stack's sole registration.
    @ViewBuilder private func stackPage(_ path: StackRoute) -> some View {
        switch path {
        case let .reader(route):
            DulcetReaderRouteView(route: route)
#if os(macOS)
                .modifier(DulcetMacShowsPageBar(isShown: showing))
                .modifier(underPlayer(isOnTop: store.readerPath(for: destination).last == route))
                .navigationBarBackButtonHidden(!showing)
#endif
                .onAppear {
                    readerPresentation.appeared(route)
                    store.navigationBindingReceipt("DulcetDestinationStack.appeared", oldPath: String(describing: readerPresentation.path),
                                                   newPath: String(describing: route), outcome: "presented")
                }
                .environment(\.dulcetReaderPage, route)
                .environment(\.dulcetListenNowShown, listenNowShown)
                .modifier(bar(drawsNotices: showing && store.readerPath.last == route))
                .modifier(DulcetZoomPage(tile: store.zoomOrigin?.route == route ? store.zoomOrigin?.tile : nil, namespace: zoom))
        case let .library(route):
            DulcetLibraryRouteView(store: store, route: route)
                .modifier(bar(drawsNotices: showing && libraryPath.wrappedValue.last == route))
        }
    }

    private var displayedSnapshot: DulcetSnapshot? {
        if showing { return store.snapshot }
        return destination == .library ? retainedLibrary : nil
    }

    private func retainLibrary() {
        guard showing, destination == .library,
              store.snapshot.selectedDestination == .library else { return }
        retainedLibrary = store.snapshot
    }

    /// `drawsNotices`: only the page on top of the stack that is showing draws the playback
    /// notices, so a hidden tab or a page underneath does not hold a second copy. Pages are
    /// matched by route, so a path holding the same page twice draws on both, the lower one
    /// covered by the top.
    private func bar(drawsNotices: Bool) -> DulcetOptionalNowPlayingBar {
        DulcetOptionalNowPlayingBar(
            store: store,
            placement: barPlacement,
            isSuppressed: store.selectedDestination == .nowPlaying,
            drawsNotices: drawsNotices,
            onOpen: barPlacement == .detailColumn ? { store.selectDestination(.nowPlaying) } : onOpenPlayer
        )
    }

    private var snapshotPath: Binding<[StackRoute]> {
        let stackDestination = destination
        let path = libraryPath
        return Binding(
            get: { path.wrappedValue.map(StackRoute.library) },
            set: { updated in
                store.navigationBindingReceipt("DulcetDestinationStack.snapshotPath[\(stackDestination)]", oldPath: String(describing: path.wrappedValue), newPath: String(describing: updated), outcome: "received")
                let routes: [DulcetLibraryRoute] = updated.compactMap { if case let .library(route) = $0 { route } else { nil } }
                guard routes.count == updated.count else {
                    store.navigationBindingReceipt("DulcetDestinationStack.snapshotPath", oldPath: String(describing: path.wrappedValue), newPath: String(describing: updated), outcome: "guard-dropped:route-type")
                    return
                }
                path.wrappedValue = routes
            }
        )
    }

    private var libraryPath: Binding<[DulcetLibraryRoute]> {
        // The destination this stack was drawn for, fixed now rather than read when the binding
        // is used. In a split view's detail the stack follows the selection, and the stack being
        // replaced writes its path back as it goes: Search's empty one as Library comes back,
        // which -- read live -- named Library and popped the album just restored to the grid;
        // and Library's, emptied, as Search is chosen, which pulled the person back to Library.
        // Only the stack that is showing Library can pop it.
        let stackDestination = destination
        return Binding(
            get: { stackDestination == .library ? store.libraryPath : [] },
            set: { path in
                // The back button and the edge swipe pop. Nothing pushes through this setter:
                // pages are pushed by the store selecting them.
                guard stackDestination == .library,
                      store.selectedDestination == .library else {
                    store.navigationBindingReceipt("DulcetDestinationStack.snapshotPath.libraryPath[\(stackDestination)]", oldPath: String(describing: store.libraryPath), newPath: String(describing: path), outcome: "guard-dropped:destination")
                    return
                }
                store.popLibrary(to: path)
            }
        )
    }
}

private struct DulcetSnapshotWatch: View {
    let store: DulcetPresentationStore
    let changed: () -> Void
    var body: some View {
        Color.clear.onChange(of: store.snapshot) { _, _ in changed() }
    }
}

private struct DulcetOptionalNowPlayingBar: ViewModifier {
    @Bindable var store: DulcetPresentationStore
    @Environment(\.dulcetPlaybackNotices) private var notices
    let placement: DulcetNowPlayingBarPlacement.Placement?
    let isSuppressed: Bool
    let drawsNotices: Bool
    let onOpen: () -> Void

    func body(content: Content) -> some View {
#if os(tvOS)
        content
#else
        if let placement {
            content.modifier(DulcetNowPlayingBarPlacement(
                store: store,
                placement: placement,
                isSuppressed: isSuppressed,
                drawsNotices: drawsNotices,
                onOpen: onOpen
            ))
        } else {
            content
                // The system accessory reserves the mini player's space, but the page
                // still owns its playback notices. A hidden stack must not draw them.
                .overlay(alignment: .bottom) {
                    if drawsNotices { DulcetPageBottomNotices(store: store, notices: notices) }
                }
        }
#endif
    }
}

/// A pushed library page. It keeps the last value it showed, so the page stays drawn while it
/// animates away after the store has already moved back to the grid.
private struct DulcetLibraryRouteView: View {
    @Bindable var store: DulcetPresentationStore
    let route: DulcetLibraryRoute
    @State private var retainedAlbum: DulcetAlbum?
    @State private var retainedArtist: DulcetArtist?

    var body: some View {
        Group {
            switch route {
            case let .album(id):
                if let album = currentAlbum(id) ?? retainedAlbum ?? heldAlbum(id) {
                    DulcetAlbumDetailView(
                        album: album,
                        tracksFailure: currentAlbum(id) == nil
                            ? nil
                            : store.snapshot.selectedAlbumTracksFailure,
                        onPlay: { store.pressPlay(.collection(.album, album.id)) { store.playAlbum(album.id, shuffle: false) } },
                        onShuffle: { store.playAlbum(album.id, shuffle: true) },
                        onActivateTrack: { track in
                            store.activateTrack(albumID: album.id, trackID: track.id)
                        },
                        onDownloadTrack: store.downloadsEnabled
                            ? { track in
                                let state = store.downloadState(for: track)
                                if state == .downloaded || state == .stale {
                                    store.removeDownload(track.id)
                                } else {
                                    store.requestDownload(track, downloadNow: state == .waitingForWiFi)
                                }
                            }
                            : nil,
                        onRetryTracks: { store.retryAlbumTracks() }
                    )
                } else {
                    // A page restored before the store has anything to draw for it -- a library
                    // read still answering -- says so rather than drawing an empty page.
                    DulcetLibraryLoadingView()
                }
            case let .artist(id):
                if let artist = currentArtist(id) ?? retainedArtist ?? heldArtist(id) {
                    DulcetArtistDetailView(
                        artist: artist,
                        albums: store.snapshot.albums.filter { $0.belongs(to: artist) },
                        onSelectAlbum: { album in store.selectAlbum(album.id) }
                    )
                } else {
                    DulcetLibraryLoadingView()
                }
            }
        }
        .onAppear(perform: retain)
        .onChange(of: store.snapshot) { _, _ in retain() }
    }

    private func currentAlbum(_ id: DulcetProviderItemID) -> DulcetAlbum? {
        store.snapshot.state == .albumDetailMultiDisc && store.snapshot.selectedAlbum?.id == id
            ? store.snapshot.selectedAlbum
            : nil
    }

    private func currentArtist(_ id: DulcetProviderItemID) -> DulcetArtist? {
        store.snapshot.state == .artistDetail && store.snapshot.selectedArtist?.id == id
            ? store.snapshot.selectedArtist
            : nil
    }

    /// A page lower in the stack than the one showing: drawn from the library the store holds,
    /// so going back reveals the page rather than a blank one while the store catches up.
    private func heldAlbum(_ id: DulcetProviderItemID) -> DulcetAlbum? {
        store.snapshot.albums.first { $0.id == id }
    }

    private func heldArtist(_ id: DulcetProviderItemID) -> DulcetArtist? {
        store.snapshot.artists.first { $0.id == id }
    }

    private func retain() {
        switch route {
        case let .album(id):
            if let album = currentAlbum(id) { retainedAlbum = album }
        case let .artist(id):
            if let artist = currentArtist(id) { retainedArtist = artist }
        }
    }
}
#endif

#if !os(tvOS)
/// A sidebar row: one of the app's destinations, or one of the library's sections.
enum DulcetSidebarSelection: Hashable {
    case destination(DulcetSidebarDestination)
    case myLibrarySection(DulcetMyLibrarySection)
    case wishlist

    /// The row lit for a page. Only My Library's sections and Wishlist have rows of their own;
    /// everything else, Browse's sections included, belongs to its destination's row.
    static func current(destination: DulcetSidebarDestination, firstRoute: DulcetReaderRoute?) -> Self {
        guard destination == .library else { return .destination(destination) }
        switch firstRoute {
        case .wishlist: return .wishlist
        case let .myLibrarySection(section): return .myLibrarySection(section)
        default: return .destination(destination)
        }
    }
}

#if os(iOS)
/// An iPad's sidebar. The Mac's is ``DulcetMacSidebar``.
struct DulcetSidebar: View {
    @Bindable var store: DulcetPresentationStore
    /// The rows to show. Now Playing is presented over the content from the now-playing bar, and
    /// has none.
    let destinations: [DulcetSidebarDestination]
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    /// The column takes more room at the accessibility text sizes: at the default width the rows'
    /// labels wrapped inside words ("Li-brary").
    private var columnWidth: (min: CGFloat, ideal: CGFloat, max: CGFloat) {
        dynamicTypeSize.isAccessibilitySize ? (360, 440, 560) : (DulcetMetrics.sidebarMinWidth, 232, 300)
    }

    var body: some View {
        VStack(spacing: 0) {
            List(selection: listSelection) {
                Section {
                    if destinations.contains(.listenNow) {
                        sidebarRow(DulcetSidebarDestination.listenNow.windowTitle, symbol: DulcetSidebarDestination.listenNow.symbolName, destination: .listenNow)
                    }
                    if destinations.contains(.browse) {
                        sidebarRow(DulcetSidebarDestination.browse.windowTitle, symbol: DulcetSidebarDestination.browse.symbolName, destination: .browse)
                    }
                    if destinations.contains(.radio) {
                        sidebarRow(DulcetSidebarDestination.radio.windowTitle, symbol: DulcetSidebarDestination.radio.symbolName, destination: .radio)
                    }
                    if destinations.contains(.library) {
                        sidebarRow(DulcetStrings.library, symbol: DulcetSidebarDestination.library.symbolName, destination: .library)
                    }
                    if destinations.contains(.library), store.librarySession?.discoverPublication?.access.showsWishlistDestination == true {
                        sidebarChoice(.wishlist) { Label(DulcetStrings.wishlist, systemImage: "arrow.down.to.line") }
                            .accessibilityLabel(DulcetStrings.wishlist)
                            .accessibilityIdentifier("wishlist.destination")
                    }
                    if destinations.contains(.search) {
                        sidebarRow(DulcetStrings.search, symbol: DulcetSidebarDestination.search.symbolName, destination: .search)
                    }
                }

            }
            .listStyle(.sidebar)

            DulcetSidebarServerStatus(store: store)
        }
        .navigationSplitViewColumnWidth(
            min: columnWidth.min,
            ideal: columnWidth.ideal,
            max: columnWidth.max
        )
    }

    private func sidebarRow(
        _ title: String,
        symbol: String,
        destination: DulcetSidebarDestination
    ) -> some View {
        sidebarChoice(.destination(destination)) { Label(title, systemImage: symbol) }
            .accessibilityLabel(title)
            .accessibilityIdentifier("dulcet.sidebar.\(destination.rawValue)")
    }

    // On iPad, List(selection:) also tells NavigationSplitView to reset its detail's
    // navigation path after the selection setter returns. That erased a route the setter
    // had just opened (the opt-in NAV receipt records the subsequent [] binding write).
    // The store owns navigation; these rows are explicit actions with the same selected
    // appearance and accessibility state.
    private var listSelection: Binding<DulcetSidebarSelection?>? { nil }

    @ViewBuilder private func sidebarChoice<Content: View>(
        _ choice: DulcetSidebarSelection, @ViewBuilder label: () -> Content
    ) -> some View {
        Button { selection.wrappedValue = choice } label: {
            label().frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .listRowBackground(selection.wrappedValue == choice ? Color.dulcetControl : Color.clear)
        .accessibilityAddTraits(selection.wrappedValue == choice ? .isSelected : [])
    }

    private var selection: Binding<DulcetSidebarSelection?> {
        Binding(
            get: {
                DulcetSidebarSelection.current(destination: store.selectedDestination,
                                               firstRoute: store.readerPath.first)
            },
            set: { selection in
                store.navigationBindingReceipt("sidebar.selection", oldPath: String(describing: store.readerPath),
                    newPath: String(describing: store.readerPath), outcome: "requested=\(String(describing: selection))")
                switch selection {
                case nil:
                    return
                case let .destination(destination):
                    store.navigate(to: destination)
                case .wishlist:
                    DulcetUIProofMarkers.record("discover-wishlist-sidebar")
                    store.showReaderPage(.wishlist)
                case let .myLibrarySection(section):
                    store.selectMyLibrarySection(section)
                }
            }
        )
    }
}
#endif

/// The server and whether it answers, at the foot of the sidebar. With no server, the Account row and
/// the page itself say so; a footer would only repeat them, so the sidebar ends at its list, as Music's
/// does.
struct DulcetSidebarServerStatus: View {
    let store: DulcetPresentationStore

    var body: some View {
        if showsServerStatus {
            Divider()
            serverStatus
                .padding(DulcetSpacing.sm)
        }
    }

    private var showsServerStatus: Bool {
        switch store.snapshot.connectivity {
        case .unavailable: return false
#if os(macOS)
        // Signed in once, it says Online even after the server went away, beside a page that can't reach it.
        case .online: return false
#endif
        default: return true
        }
    }

    @ViewBuilder
    private var serverStatus: some View {
        switch store.snapshot.connectivity {
        case let .online(serverName):
            HStack(spacing: DulcetSpacing.xs) {
                DulcetStatusDot(color: .green)
                VStack(alignment: .leading, spacing: 2) {
                    Text(serverName)
                        .font(.subheadline.weight(.medium))
                    Text(DulcetStrings.online)
                        .font(.caption)
                        .dulcetForeground(.secondaryTextOnThinMaterial)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            .accessibilityLabel(DulcetStrings.serverStatus(serverName))
        case .disconnected:
            Label(DulcetStrings.offline, systemImage: "wifi.slash")
                .font(.caption)
                .dulcetForeground(.secondaryTextOnThinMaterial)
                .frame(maxWidth: .infinity, alignment: .leading)
        case let .connectionFailed(failure):
            Label(failure.isAnotherServer ? DulcetStrings.readerPageDifferentServer : DulcetStrings.connectionFailed, systemImage: "exclamationmark.circle")
                .font(.caption)
                .dulcetForeground(.primaryTextOnThinMaterial)
                .frame(maxWidth: .infinity, alignment: .leading)
        case let .offline(lastSyncedDescription):
            HStack(spacing: DulcetSpacing.xs) {
                DulcetStatusDot(color: .dulcetOffline)
                VStack(alignment: .leading, spacing: 2) {
                    Text(DulcetStrings.offline)
                        .font(.subheadline.weight(.medium))
                    Text(DulcetStrings.lastSynced(lastSyncedDescription))
                        .font(.caption)
                        .dulcetForeground(.secondaryTextOnThinMaterial)
                        .lineLimit(nil)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
        case .unavailable:
            EmptyView()
        }
    }
}
#endif

/// The player while nothing is loaded.
private struct DulcetNothingPlayingView: View {
    let store: DulcetPresentationStore

    var body: some View {
        DulcetStateMessage(
            symbol: "music.note",
            title: DulcetStrings.nowPlayingUnavailableTitle,
            message: DulcetStrings.nowPlayingUnavailableBody,
            action: DulcetStateAction(
                DulcetStrings.goToLibrary,
                isDefaultAction: false,
                accessibilityIdentifier: "dulcet.now-playing.empty.library"
            ) { store.navigate(to: .library) }
        )
    }
}

private struct DulcetStateSurface: View {
    @Bindable var store: DulcetPresentationStore
#if os(macOS)
    @Environment(\.openSettings) private var openSettings
#endif
    var allowsProgrammaticFocus = true
    /// Inside a navigation stack, album and artist pages are pushed on top of the grid rather
    /// than replacing it, so the grid stays the stack's root in those states.
    var libraryAsStackRoot = false
    /// Draws this snapshot instead of the store's: a hidden tab keeping what it last showed.
    var snapshotOverride: DulcetSnapshot?
    /// Draws this section whatever shows: on Apple TV the page behind the player.
    var section: DulcetSidebarDestination?

    private var snapshot: DulcetSnapshot { snapshotOverride ?? store.snapshot }
    private var shown: DulcetSidebarDestination {
        section ?? (snapshotOverride == nil ? store.selectedDestination : snapshot.selectedDestination)
    }

    /// Nobody has signed in to a server here, and this section has nothing to show before that.
    private var asksForServer: Bool {
        guard store.librarySession?.mode == DulcetLibraryReaderMode.none else { return false }
        // Between two saved servers, and with one that is only being connected, nothing is open for a moment either.
        switch snapshot.accountConnection {
        case .saved, .connecting, .connected: return false
        case .idle, .failed: break
        }
#if os(tvOS)
        return [.listenNow, .browse, .radio, .search].contains(shown)
#else
        return [.listenNow, .browse, .radio].contains(shown)
#endif
    }

    var body: some View {
        if asksForServer {
#if os(tvOS)
            let offersDemo = false
#else
            let offersDemo = shown == .listenNow
#endif
            DulcetEmptyLibraryView(offersDemo: offersDemo, onConnect: openAccount)
                .dulcetNavigationTitle(shown.windowTitle, keepsTVNavigationBar: true)
        } else {
            surface
        }
    }

    @ViewBuilder private var surface: some View {
        switch shown {
        case .settings:
            DulcetAccountConnectionView(
                store: store,
                allowsProgrammaticFocus: allowsProgrammaticFocus
            )
        case .listenNow:
            if store.readerOwnsLibrary { DulcetListenNowView() } else { librarySurface }
        case .radio:
            if store.readerOwnsLibrary { DulcetRadioView() } else { librarySurface }
        case .library, .browse:
            if store.readerOwnsLibrary {
                DulcetReaderCollectionRoot(destination: shown)
            } else {
                librarySurface
            }
        case .search where store.readerOwnsLibrary:
            DulcetReaderSearchScreen(store: store)
        case .search:
            DulcetSearchView(
                snapshot: snapshot,
                searchQuery: $store.searchQuery,
                onLoadMore: store.loadMoreSearchResults,
                onRetry: store.retrySearch,
                onActivateResult: store.activateSearchResult,
                focusRequested: store.searchFocusRequested,
                onFocusRequestHandled: store.searchFocusRequestHandled
            )
#if os(macOS)
            .modifier(DulcetMacSearchField(text: $store.searchQuery) {})
#endif
        case .nowPlaying:
            // Also under a page opened in it, when the state is that page's.
            if let player = snapshot.nowPlaying, snapshot.state != .nowPlayingPreparing, snapshot.state != .nowPlayingFailed {
                DulcetNowPlayingView(
                    player: player,
                    onControl: store.sendPlaybackControl,
                    onEdit: store.editQueue
                )
#if os(macOS)
                .dulcetPlayerWindowToolbar(store: store, track: player.current)
                // Outside the toolbar, or its arrow has no list to read.
                .dulcetSongRequests(for: [player.current])
#endif
            } else if snapshot.state == .nowPlayingPreparing {
                DulcetPlaybackPreparingView()
            } else if snapshot.state == .nowPlayingFailed {
                DulcetPlaybackFailedView(
                    failure: snapshot.playbackFailure,
                    onControl: store.sendPlaybackControl
                )
                .dulcetNavigationTitle(DulcetSidebarDestination.nowPlaying.windowTitle)
            } else {
                DulcetNothingPlayingView(store: store)
                    .dulcetNavigationTitle(DulcetSidebarDestination.nowPlaying.windowTitle)
            }
        }
    }

    private func openAccount() {
#if os(macOS)
        openSettings()
#else
        store.selectDestination(.settings)
#endif
    }

    @ViewBuilder
    private var librarySurface: some View {
        switch snapshot.state {
        case .accountSavedDisconnected:
            if case let .saved(serverName) = snapshot.accountConnection {
                DulcetSavedAccountLibraryView(serverName: serverName) {
                    store.reconnectAccount()
                }
                .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
            } else {
                DulcetEmptyLibraryView(onConnect: openAccount)
                    .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
            }
        case .emptyLibraryNoAccount:
            DulcetEmptyLibraryView(onConnect: openAccount)
                .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
        case .emptyLibraryConnected:
            DulcetEmptyLibraryView(connected: true)
                .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
        case .libraryLoading:
            DulcetLibraryLoadingView()
                .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
        case .libraryError:
            DulcetLibraryErrorView(failure: snapshot.libraryFailure) {
                store.selectDestination(.library)
            }
            .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
        // One case, so the grid under a pushed page is the same view as the grid itself: split
        // across two cases it was rebuilt on every push, and back returned to its top.
        case .libraryBrowse,
             .albumDetailMultiDisc where libraryAsStackRoot,
             .artistDetail where libraryAsStackRoot:
            libraryBrowse
        case .albumDetailMultiDisc:
            if let album = snapshot.selectedAlbum {
                DulcetAlbumDetailView(
                    album: album,
                    tracksFailure: snapshot.selectedAlbumTracksFailure,
                    onPlay: { store.pressPlay(.collection(.album, album.id)) { store.playAlbum(album.id, shuffle: false) } },
                    onShuffle: { store.playAlbum(album.id, shuffle: true) },
                    onActivateTrack: { track in
                        store.activateTrack(albumID: album.id, trackID: track.id)
                    },
                    onDownloadTrack: store.downloadsEnabled
                        ? { track in
                            let state = store.downloadState(for: track)
                            if state == .downloaded || state == .stale {
                                store.removeDownload(track.id)
                            } else {
                                store.requestDownload(track, downloadNow: state == .waitingForWiFi)
                            }
                        }
                        : nil,
                    onRetryTracks: { store.retryAlbumTracks() }
                )
            } else {
                DulcetEmptyLibraryView(connected: true)
                    .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
            }
        case .artistDetail:
            if let artist = snapshot.selectedArtist {
                DulcetArtistDetailView(
                    artist: artist,
                    albums: snapshot.albums.filter { $0.belongs(to: artist) },
                    onSelectAlbum: { album in store.selectAlbum(album.id) }
                )
            } else {
                DulcetEmptyLibraryView(connected: true)
                    .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
            }
        case .offlineMetadataOnly:
            DulcetOfflineLibraryView(
                snapshot: snapshot,
                onActivateTrack: { track in
                    guard let album = snapshot.albums.first(where: {
                        $0.tracks.contains(where: { $0.id == track.id })
                    }) else { return }
                    store.activateTrack(albumID: album.id, trackID: track.id)
                }
            )
                .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
        default:
            DulcetEmptyLibraryView(connected: snapshot.accountConnected)
                .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
        }
    }
}

private extension DulcetStateSurface {
    var libraryBrowse: some View {
        DulcetLibraryBrowseView(
            snapshot: snapshot,
            onSelectAlbum: { album in store.selectAlbum(album.id) },
            onSelectArtist: { artist in store.showArtist(artist.id) },
            onPlayAll: { store.playLibrary(shuffle: false) },
            onShuffle: { store.playLibrary(shuffle: true) }
        )
        .dulcetNavigationTitle(DulcetSidebarDestination.library.windowTitle, keepsTVNavigationBar: true)
    }
}

extension DulcetSidebarDestination {
    /// The stack with a note came with the 26 systems; before them the name draws nothing.
    private static var musicStackSymbol: String {
        if #available(iOS 26.0, macOS 26.0, tvOS 26.0, *) { "music.note.square.stack" } else { "square.stack" }
    }

    var symbolName: String {
        switch self {
        case .listenNow: "house"
        case .library: Self.musicStackSymbol
        case .browse: "square.grid.2x2"
        case .radio: "dot.radiowaves.left.and.right"
        case .search: "magnifyingglass"
        case .nowPlaying: "waveform"
        case .settings: "server.rack"
        }
    }

    var windowTitle: String {
        switch self {
        case .listenNow: DulcetStrings.homeTab
        case .browse: DulcetStrings.newTab
        case .radio: DulcetStrings.radioTab
        case .library: DulcetStrings.library
        case .search: DulcetStrings.search
        case .nowPlaying: DulcetStrings.nowPlaying
        case .settings: DulcetStrings.accountSection
        }
    }
}
#endif
