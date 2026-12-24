import Foundation
import SwiftUI
import Testing
@testable import DulcetKit
#if os(macOS)
import AppKit
#endif

@Test
func localizedLibraryCountsSelectPluralCategoriesForVisibleAndAccessibilityCopy() {
    #expect(DulcetStrings.albumCount(0) == "0 albums")
    #expect(DulcetStrings.albumCount(1) == "1 album")
    #expect(DulcetStrings.albumCount(2) == "2 albums")
    #expect(DulcetStrings.trackCount(0) == "0 songs")
    #expect(DulcetStrings.trackCount(1) == "1 song")
    #expect(DulcetStrings.trackCount(2) == "2 songs")
    #expect(DulcetStrings.readerCount(.tracks, 0) == "0 songs")
    #expect(DulcetStrings.readerCount(.tracks, 1) == "1 song")
    #expect(DulcetStrings.readerCount(.tracks, 2) == "2 songs")
    #expect(DulcetStrings.discoverEditionTitle("2026", 1) == "2026 · 1 song")
    #expect(DulcetStrings.discoverEditionTitle("2026", nil) == "2026")
    // Offline search never counts what it searched as "on this device": most of it is not downloaded.
    #expect(DulcetReaderCopy.searchScopeLabel(.deviceOffline(nil)) == nil)

    let accessibility = DulcetStrings.albumAccessibility(
        "One Track",
        artists: "Fixture Artist",
        tracks: DulcetStrings.trackCount(1)
    )
    #expect(accessibility == "One Track, Fixture Artist, 1 song")
    #expect(!accessibility.contains("1 songs"))
}

@Test
func localizedIdentifierNumbersNeverUseQuantityGrouping() {
    for localeIdentifier in ["en_US", "de_DE", "fr_FR", "hi_IN"] {
        let identifier = DulcetStrings.identifierNumber(
            2026,
            locale: Locale(identifier: localeIdentifier)
        )
        #expect(identifier == "2026", "identifier grouped in \(localeIdentifier)")
    }

    #expect(
        DulcetStrings.albumMetadata(year: 2026, trackCount: 4)
            == "2026 · 4 songs"
    )
    #expect(DulcetStrings.discTitle(2026) == "Disc 2026")
}

@Test
func responsiveLibraryGridColumnsFollowExplicitContainerWidth() {
    // Geometry is spelled out rather than taken from DulcetSpacing, because those tokens are
    // deliberately larger on tvOS (xs 12 vs 8, lg 36 vs 24). Feeding them in made the expected
    // column counts platform-dependent: at a 700-point detail width with a 150-point minimum item,
    // the same call yields 4 columns on macOS and 3 on tvOS, so this test failed the moment the
    // package was compiled for tvOS. Getting fewer columns on a TV is correct behaviour, not a
    // defect — what this test exists to pin is the arithmetic in columnCount, which must not depend
    // on the platform. The values below are the non-tvOS ones the expectations were authored
    // against.
    let captureDetailWidth = DulcetMetrics.captureWidth - 233
    let contentInsets: CGFloat = 48
    let itemSpacing: CGFloat = 8
    let wideItemSpacing: CGFloat = 16

    #expect(DulcetResponsiveGridLayout.columns(
        containerWidth: captureDetailWidth,
        horizontalInsets: contentInsets,
        minimumItemWidth: 180,
        spacing: itemSpacing,
        alignment: .leading
    ).count == 4)
    #expect(DulcetResponsiveGridLayout.columns(
        containerWidth: captureDetailWidth,
        horizontalInsets: contentInsets,
        minimumItemWidth: 150,
        spacing: itemSpacing,
        alignment: .top
    ).count == 5)

    let narrowerDetailWidth: CGFloat = 700
    #expect(DulcetResponsiveGridLayout.columns(
        containerWidth: narrowerDetailWidth,
        horizontalInsets: contentInsets,
        minimumItemWidth: 180,
        spacing: itemSpacing,
        alignment: .leading
    ).count == 3)
    #expect(DulcetResponsiveGridLayout.columns(
        containerWidth: narrowerDetailWidth,
        horizontalInsets: contentInsets,
        minimumItemWidth: 150,
        spacing: itemSpacing,
        alignment: .top
    ).count == 4)
    #expect(DulcetResponsiveGridLayout.columns(
        containerWidth: 280,
        horizontalInsets: contentInsets,
        minimumItemWidth: 190,
        spacing: wideItemSpacing,
        alignment: .top
    ).count == 1)
}

@Test
func albumGridFillsAvailableWidthIncludingAccessibilityAndResizing() {
    // Literal proposals pin the reviewed phone, iPad and desktop geometry independently
    // of platform spacing tokens. Fixed covers or a 220-point cap leave these widths short.
    for (width, compact, accessibility, columns) in [
        (319.0, true, false, 2), (319.0, true, true, 1),
        (288.0, true, false, 2), (976.0, false, false, 5),
        (820.0, false, false, 4), (820.0, false, true, 3),
        (180.0, true, false, 1), (0.0, true, true, 1)
    ] {
        let grid = DulcetResponsiveGridLayout.albums(
            availableWidth: width, compact: compact, accessibility: accessibility
        )
        #expect(grid.columns == columns)
        #expect(abs(CGFloat(grid.columns) * grid.tileWidth
                    + CGFloat(grid.columns - 1) * grid.spacing - width) < 0.001)
        #expect(grid.gridItems.count == columns)
        if compact && accessibility {
            #expect(grid.tileWidth == CGFloat(width))
        }
    }
    let fractional = DulcetResponsiveGridLayout.albums(
        availableWidth: 351, compact: true, accessibility: false
    )
    #expect(fractional.tileWidth == 167.5)
}

@Test
func aPageOfCoversHasMusicsColumnsOnTheMac() {
    let columns = { (width: CGFloat, compact: Bool, accessibility: Bool) in
        let grid = DulcetResponsiveGridLayout.covers(availableWidth: width, compact: compact, accessibility: accessibility)
        #expect(abs(CGFloat(grid.columns) * grid.tileWidth
                    + CGFloat(grid.columns - 1) * grid.spacing - width) < 0.001)
        return grid.columns
    }
    #if os(macOS)
    // Music beside its sidebar, in windows 1,180 and 1,518 points wide, and the smallest: the same with
    // scroll bars that are always shown.
    for scrollBar in [0.0, 17] {
        #expect(columns(930 - scrollBar, false, false) == 4)
        #expect(columns(1_268 - scrollBar, false, false) == 5)
        #expect(columns(620 - scrollBar, false, false) == 3)
    }
    // The smallest window at the largest text, with the sidebar as wide as it then is.
    #expect(columns(560, false, true) == 2)
    #else
    #expect(columns(820, false, false) == 4)
    #expect(columns(820, false, true) == 3)
    #expect(columns(351, true, false) == 2)
    #endif
}

@Test @MainActor
func fixtureRendersEveryDeclaredDistinctState() {
    let source = DulcetDeterministicFixture()
    let snapshots = DulcetPresentationState.allCases.map(source.snapshot)

    #expect(snapshots.count == DulcetPresentationState.allCases.count)
    #expect(Set(snapshots.map(\.state)) == Set(DulcetPresentationState.allCases))
    // Naming the disconnected states rather than counting the connected ones. The count was
    // hardcoded at 20 and broke the moment an unrelated state was added, which says nothing about
    // whether account connectivity is modelled correctly -- only that the total moved. This set is
    // the actual invariant: a fixture state reports no connected account exactly when it represents
    // one, so adding a library or playback state leaves it untouched and changing what "connected"
    // means fails it.
    let disconnected = Set(snapshots.filter { !$0.accountConnected }.map(\.state))
    #expect(disconnected == [
        .accountConnectIdle,
        .accountConnectEmpty,
        .accountConnecting,
        .accountSavedDisconnected,
        .accountErrorInput,
        .accountErrorTransport,
        .accountErrorSecurity,
        .accountErrorProtocol,
        .accountErrorServer,
        .accountErrorAuthentication,
        .accountErrorCapability,
        .accountErrorPersistence,
        .emptyLibraryNoAccount,
    ])
}

@Test @MainActor
func savedAccountFixtureIsConfiguredButDisconnected() {
    let snapshot = DulcetDeterministicFixture().snapshot(for: .accountSavedDisconnected)

    #expect(snapshot.state == .accountSavedDisconnected)
    #expect(snapshot.selectedDestination == .library)
    #expect(!snapshot.accountConnected)
    #expect(snapshot.accountConnection == .saved(serverName: "music.example.invalid"))
    #expect(snapshot.connectivity == .disconnected(serverName: "music.example.invalid"))
    #expect(snapshot.albums.isEmpty)
}

@Test @MainActor
func fixtureCarriesEveryAwkwardSeedCorpusCase() {
    let snapshot = DulcetDeterministicFixture().snapshot(for: .libraryBrowse)
    let tracks = snapshot.albums.flatMap(\.tracks) + snapshot.looseTracks

    #expect(tracks.contains { $0.title == "Étude 東京" })
    #expect(snapshot.albums.first { $0.title == "Double Lines" }?.discNumbers == [1, 2])
    #expect(snapshot.albums.first { $0.title == "Several Album Artists" }?.albumArtists.count == 3)
    #expect(tracks.contains { $0.albumTitle == nil })
    #expect(tracks.contains { $0.title.count > 300 })
    #expect(snapshot.albums.first { $0.title == "Paging Atlas" }?.tracks.count == 300)
    #expect(tracks.contains { $0.duration == .seconds(29) })
    #expect(tracks.contains { $0.duration == .seconds(31) })
}

@Test @MainActor
func offlineFixtureKeepsMetadataAndDisablesPlayback() {
    let snapshot = DulcetDeterministicFixture().snapshot(for: .offlineMetadataOnly)
    let tracks = snapshot.albums.flatMap(\.tracks) + snapshot.looseTracks

    #expect(!snapshot.albums.isEmpty)
    #expect(!tracks.isEmpty)
    #expect(tracks.allSatisfy { $0.availability == .metadataOnly })
}

@Test @MainActor
func searchFixtureIsServerOnlyStructuredAndProviderScoped() {
    let snapshot = DulcetDeterministicFixture().snapshot(for: .searchResults)

    #expect(Set(snapshot.searchResults.map(\.id)).count == snapshot.searchResults.count)
    #expect(snapshot.searchResults.count == 6)
    #expect(snapshot.searchResults.allSatisfy { $0.id.providerInstanceID == "deterministic-fixture" })
    #expect(snapshot.searchResults.contains { !$0.credits.isEmpty })
    #expect(snapshot.searchResults.contains { $0.duration == .seconds(188) })
    #expect(snapshot.searchHasMoreKinds == [.track, .album])
    #expect(DulcetStrings.searchResultCount(1) == "1 result")
    #expect(DulcetStrings.searchResultCount(snapshot.searchResults.count) == "6 results")
    #expect(
        DulcetStrings.searchSummary
            == "Results come from the connected server. Search begins after two characters."
    )
}

@Test @MainActor
func deterministicTLSFixtureCarriesPresentableSpecificFailure() {
    let snapshot = DulcetDeterministicFixture().snapshot(for: .tlsUntrusted)
    guard case let .connectionFailed(.tlsUntrusted(failure)) = snapshot.connectivity else {
        Issue.record("TLS fixture did not carry the expected typed connection failure")
        return
    }

    #expect(failure.reason.localizedCaseInsensitiveContains("expired"))
    #expect(failure.technicalDetail.localizedCaseInsensitiveContains("OS-trusted"))
    #expect(!failure.technicalDetail.contains("http"))
    #expect(failure.serverName == "Listening Room")
    #expect(DulcetStrings.tlsRemedyBody.localizedCaseInsensitiveContains("operating-system"))
    #expect(DulcetLinks.certificateInstallationGuide.host == "support.apple.com")
    #expect(DulcetLinks.certificateInstallationGuide.path.contains("add-certificates-to-a-keychain"))

    #expect(snapshot.accountConnection == .idle)
    #expect(snapshot.accountForm == .empty)

    let stableLinkControl = DulcetDeterministicFixture().snapshot(for: .accountErrorSecurity)
    guard case let .failed(failure) = stableLinkControl.accountConnection else {
        Issue.record("security account fixture did not carry the expected failed status")
        return
    }
    #expect(failure.kind == .tlsUntrusted)

    let populatedTLSControl = DulcetDeterministicFixture().snapshot(
        for: .tlsUntrustedPopulatedForm
    )
    #expect(populatedTLSControl.connectivity == snapshot.connectivity)
    #expect(populatedTLSControl.accountConnection == snapshot.accountConnection)
    #expect(populatedTLSControl.accountForm != .empty)

    let emptyNonTLSControl = DulcetDeterministicFixture().snapshot(for: .accountConnectEmpty)
    #expect(emptyNonTLSControl.accountConnection == snapshot.accountConnection)
    #expect(emptyNonTLSControl.accountForm == snapshot.accountForm)
}

@Test @MainActor
func storeRoutesSemanticActionsWithoutExposingFixtureSelection() {
    let source = DulcetDeterministicDataSource(initialState: .libraryBrowse)
    let store = DulcetPresentationStore(source: source)

    store.selectDestination(.search)
    #expect(store.snapshot.state == .searchResults)

    store.searchQuery = "東京"
    #expect(store.snapshot.searchQuery == "東京")
}

@Test @MainActor
func storeAcceptsSnapshotsPushedByADataSource() {
    let fixture = DulcetDeterministicFixture()
    let source = PushingTestDataSource(
        initialSnapshot: fixture.snapshot(for: .libraryBrowse)
    )
    let store = DulcetPresentationStore(source: source)

    source.publish(fixture.snapshot(for: .offlineMetadataOnly))

    #expect(store.snapshot.state == .offlineMetadataOnly)
    #expect(store.selectedDestination == .library)
    #expect(store.snapshot.connectivity == .offline(lastSyncedDescription: "Today at 14:28 UTC"))
}

@Test @MainActor
func aLibraryReadStillLoadingKeepsTheStackItIsAnswering() throws {
    let fixture = DulcetDeterministicFixture()
    let source = PushingTestDataSource(initialSnapshot: fixture.snapshot(for: .libraryBrowse))
    let store = DulcetPresentationStore(source: source)
    source.publish(fixture.snapshot(for: .artistDetail))
    source.publish(fixture.snapshot(for: .albumDetailMultiDisc))
    let stack = store.libraryPath
    #expect(stack.count == 2, "an artist, then an album pushed on it")

    // A read still loading shows no page, and it is not the grid either: it is the answer to a
    // page that was asked for, so the stack under it is kept.
    let loading = fixture.snapshot(for: .libraryLoading)
    #expect(loading.selectedDestination == .library)
    #expect(DulcetLibraryRoute.page(in: loading) == nil)
    source.publish(loading)
    #expect(store.libraryPath == stack)

    // The page it was loading comes back where it was; the grid, once it is the answer, empties it.
    source.publish(fixture.snapshot(for: .albumDetailMultiDisc))
    #expect(store.libraryPath == stack)
    source.publish(fixture.snapshot(for: .libraryBrowse))
    #expect(store.libraryPath.isEmpty)
}

@Test @MainActor
func replaceableSourceControlsRecentlyAddedOrdering() {
    let fixture = DulcetDeterministicFixture()
    let original = fixture.snapshot(for: .libraryBrowse)
    let reversed = Array(original.recentlyAddedTracks.reversed())
    let source = PushingTestDataSource(initialSnapshot: original)
    let store = DulcetPresentationStore(source: source)

    source.publish(DulcetSnapshot(
        state: original.state,
        selectedDestination: original.selectedDestination,
        accountConnected: original.accountConnected,
        connectivity: original.connectivity,
        albums: original.albums,
        looseTracks: original.looseTracks,
        recentlyAddedTracks: reversed,
        selectedAlbum: original.selectedAlbum,
        nowPlaying: original.nowPlaying,
        searchQuery: original.searchQuery,
        searchResults: original.searchResults,
        captureDate: original.captureDate
    ))

    #expect(store.snapshot.recentlyAddedTracks.map(\.id) == reversed.map(\.id))
}

@Test
func localizedPresentationFormattingOwnsFormerViewLiterals() {
    #expect(DulcetStrings.playbackProgress(elapsed: "2:22", duration: "3:45") == "2:22 of 3:45")
    #expect(DulcetStrings.volumeValue(0.68) == "68%")
    #expect(DulcetStrings.audioFormat(codec: "FLAC", sampleRateKilohertz: 44.1) == "FLAC · 44.1 kHz")
    #expect(DulcetStrings.playingOn("Studio Display") == "Playing on Studio Display")
}

@Test @MainActor
func songRowSeparatorFollowsTheTitleAtAccessibilitySizes() {
    let metrics = DulcetSongRowMetrics()
    #expect(metrics.titleLeading(showsIndex: false, showsArtwork: true, dynamicTypeSize: .large)
            == metrics.artworkSize + DulcetSpacing.xs)
    #expect(metrics.titleLeading(showsIndex: false, showsArtwork: true, dynamicTypeSize: .accessibility5) == 0)
    #expect(metrics.titleLeading(showsIndex: true, showsArtwork: false, dynamicTypeSize: .accessibility5)
            == metrics.indexColumnWidth + DulcetSpacing.xs)
}

@Test @MainActor
func reselectingLibraryFromAlbumDetailReturnsToLibraryRoot() {
    let source = DulcetDeterministicDataSource(initialState: .albumDetailMultiDisc)
    let store = DulcetPresentationStore(source: source)

    #expect(store.selectedDestination == .library)
    #expect(store.snapshot.state == .albumDetailMultiDisc)

    store.selectDestination(.library)

    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.selectedDestination == .library)
}

#if os(macOS)
@Test @MainActor
func accountFieldsResolveToEqualIntrinsicHeights() async {
    let store = DulcetPresentationStore(
        source: DulcetDeterministicDataSource(initialState: .tlsUntrusted)
    )
    let view = NSHostingView(rootView: DulcetAccountConnectionView(
        store: store,
        allowsProgrammaticFocus: false
    ))
    view.sizingOptions = []
    view.frame = NSRect(x: 0, y: 0, width: 947, height: 728)
    view.layoutSubtreeIfNeeded()
    view.displayIfNeeded()

    // A grouped Form realizes its rows in a window, after the next layout turn.
    let window = NSWindow(contentRect: view.frame, styleMask: [.titled], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = view
    window.orderBack(nil)
    defer { window.close() }
    let deadline = ContinuousClock.now.advanced(by: .seconds(5))
    while accountTextFields(in: view).count != 3, ContinuousClock.now < deadline {
        view.layoutSubtreeIfNeeded()
        try? await Task.sleep(for: .milliseconds(20))
    }
    view.layoutSubtreeIfNeeded()
    let fields = accountTextFields(in: view)
    #expect(fields.count == 3)
    let assignedHeights = fields.map(\.frame.height)
    let intrinsicHeights = fields.map(\.intrinsicContentSize.height)
    // Assert the measured product invariant directly: the capture-sized proposal must not compress
    // any hosted field below its native ideal. Runtime intrinsic values keep the test valid if
    // native controls or accessibility sizing change.
    #expect(Set(assignedHeights).count == 1)
    #expect(assignedHeights == intrinsicHeights)
}

@Test @MainActor
func searchFieldUsesTheNativeWindowToolbarAcrossFlexibleContentStates() async throws {
    for state in [DulcetPresentationState.searchIdle, .searchEmpty] {
        let store = DulcetPresentationStore(
            source: DulcetDeterministicDataSource(initialState: state)
        )
        let view = NSHostingView(rootView: DulcetRootView(store: store))
        view.sceneBridgingOptions = [.toolbars]
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 947, height: 728),
            styleMask: [.titled, .closable, .resizable, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        window.isReleasedWhenClosed = false
        window.contentView = view
        window.makeKeyAndOrderFront(nil)
        defer { window.close() }

        var searchField: NSSearchField?
        let deadline = ContinuousClock.now.advanced(by: .seconds(5))
        repeat {
            view.superview?.layoutSubtreeIfNeeded()
            searchField = window.toolbar?.items.lazy.compactMap(\.dulcetSearchField).first
            if let field = searchField, field.window === window, field.frame.height > 0 {
                break
            }
            try await Task.sleep(for: .milliseconds(50))
        } while ContinuousClock.now < deadline

        let field = try #require(searchField, "\(state.rawValue) must publish a native search field in the toolbar")
        #expect(field.window === window)
        #expect(field.placeholderString == DulcetStrings.searchPrompt)
        #expect(field.frame.height >= field.intrinsicContentSize.height)
        #expect(textFields(in: view, matching: [DulcetStrings.searchPrompt]).isEmpty)
    }
}

@MainActor @Observable
private final class PushedPages { var path: [Int] = [] }

private struct PushedPageHost: View {
    @Bindable var pages: PushedPages
    var body: some View {
        NavigationSplitView { Text(verbatim: "Sidebar") } detail: {
            NavigationStack(path: $pages.path) {
                Text(verbatim: "Root").navigationDestination(for: Int.self) { _ in
                    Text(verbatim: "Page").toolbar { ToolbarItem(placement: .primaryAction) { Button("Pushed") {} } }
                }
            }
        }
        .dulcetPlainWindowToolbar()
    }
}

/// The Mac's toolbar buttons are plain symbols on the bar: the system's sidebar and Back buttons
/// as well as a page's own, including those a page adds once the window is up.
@Test @MainActor
func macToolbarButtonsDrawNoGlassOfTheirOwn() async throws {
    guard #available(macOS 26, *) else { return }
    let pages = PushedPages()
    let view = NSHostingView(rootView: PushedPageHost(pages: pages))
    view.sceneBridgingOptions = [.toolbars]
    let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 947, height: 728),
                          styleMask: [.titled, .closable, .resizable, .fullSizeContentView],
                          backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = view
    window.orderBack(nil)
    defer { window.close() }

    // The buttons are the items with a view; the spacer and the sidebar's separator have none.
    func buttons(atLeast count: Int) async throws -> [NSToolbarItem] {
        let deadline = ContinuousClock.now.advanced(by: .seconds(5))
        var found: [NSToolbarItem] = []
        repeat {
            view.superview?.layoutSubtreeIfNeeded()
            found = window.toolbar?.items.filter { $0.view != nil } ?? []
            if found.count >= count { break }
            try await Task.sleep(for: .milliseconds(50))
        } while ContinuousClock.now < deadline
        return found
    }

    let root = try await buttons(atLeast: 1)
    #expect(root.count == 1, "the system's sidebar button: \(root.map(\.label))")
    #expect(root.allSatisfy { !$0.isBordered })
    pages.path = [1]
    let pushed = try await buttons(atLeast: 3)
    #expect(pushed.count == 3, "sidebar, Back and the page's own: \(pushed.map(\.label))")
    #expect(pushed.allSatisfy { !$0.isBordered })
}

@MainActor
private func accountTextFields(in root: NSView) -> [NSTextField] {
    var fields: [NSTextField] = []
    func visit(_ view: NSView) {
        // Form's SwiftUI accessibility proxies carry the identifiers; its native field views
        // are editable NSTextFields, and blank credentials have no placeholder to query.
        if let field = view as? NSTextField, field.isEditable {
            fields.append(field)
        }
        view.subviews.forEach(visit)
    }
    visit(root)
    return fields.sorted { lhs, rhs in
        lhs.convert(lhs.bounds, to: root).maxY > rhs.convert(rhs.bounds, to: root).maxY
    }
}

@MainActor
private func textFields(in root: NSView, matching placeholders: Set<String>) -> [NSTextField] {
    var fields: [NSTextField] = []
    func visit(_ view: NSView) {
        if let field = view as? NSTextField,
           let placeholder = field.placeholderString,
           placeholders.contains(placeholder) {
            fields.append(field)
        }
        view.subviews.forEach(visit)
    }
    visit(root)
    return fields.sorted { lhs, rhs in
        lhs.convert(lhs.bounds, to: root).maxY > rhs.convert(rhs.bounds, to: root).maxY
    }
}

// Deliberately `async`, and deliberately NOT `RunLoop.main.run(until:)`. SwiftUI needs a main
// run-loop turn to publish the window title, but this test takes one per presentation state, and
// pumping the run loop synchronously HOLDS the main actor for the whole sweep. Swift Testing runs
// tests concurrently in one process, so that starves every other @MainActor test — which is not
// hypothetical: the blocking form made serverSearchDebouncesCancelsAndPagesEachResultTypeIndependently
// fail, because its settle expired while this test owned the main actor. Awaiting yields the actor
// and still lets the run loop turn.
@Test @MainActor
func everyPresentationStatePublishesItsDestinationWindowTitle() async {
    for state in DulcetPresentationState.allCases {
        let source = DulcetDeterministicDataSource(initialState: state)
        let store = DulcetPresentationStore(source: source)
        let hostingView = NSHostingView(rootView: DulcetRootView(store: store))
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 1_180, height: 760),
            styleMask: [.titled, .closable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.isReleasedWhenClosed = false
        window.contentView = hostingView
        window.makeKeyAndOrderFront(nil)
        defer { window.close() }

        hostingView.layoutSubtreeIfNeeded()
        try? await Task.sleep(for: .milliseconds(20))

        let expectedTitle = if state == .albumDetailMultiDisc {
            store.snapshot.selectedAlbum?.title ?? DulcetSidebarDestination.library.windowTitle
        } else if state == .artistDetail {
            store.snapshot.selectedArtist?.name ?? DulcetSidebarDestination.library.windowTitle
        } else {
            store.snapshot.selectedDestination.windowTitle
        }
        #expect(
            window.title == expectedTitle,
            "\(state.rawValue) published \(window.title) instead of \(expectedTitle)"
        )
    }
}

@Test @MainActor
func registeredColorPairsMeetWCAGAAInBothAppearances() throws {
    for appearanceName in [NSAppearance.Name.aqua, .darkAqua] {
        for pair in DulcetRegisteredContrastPair.allCases {
            let sample = try renderedContrastSample(
                foreground: pair.foreground,
                backgroundLayers: pair.backgroundLayers,
                appearanceName: appearanceName
            )
            print(
                "WCAG REGISTERED CONTRAST pair=\(pair.rawValue) appearance=\(appearanceName.rawValue) "
                    + "foreground=\(sample.foreground.hexRGB) background=\(sample.background.hexRGB) "
                    + "ratio=\(String(format: "%.3f", sample.ratio)) minimum=\(pair.minimumRatio)"
            )
            #expect(
                sample.ratio >= pair.minimumRatio,
                "\(pair.rawValue) in \(appearanceName.rawValue) is \(sample.ratio):1, below \(pair.minimumRatio):1"
            )
        }
    }
}

@Test @MainActor
func renderedFixtureStatesExerciseEveryRegisteredContrastPair() {
    var observed: Set<DulcetRegisteredContrastPair> = []

    for state in DulcetPresentationState.allCases {
        let store = DulcetPresentationStore(
            source: DulcetDeterministicDataSource(initialState: state)
        )
        let view = NSHostingView(rootView: DulcetCaptureView(store: store)
            .onDulcetRegisteredContrastPairs { observed.formUnion($0) })
        view.frame = NSRect(
            x: 0,
            y: 0,
            width: DulcetMetrics.captureWidth,
            height: DulcetMetrics.captureHeight
        )
        view.layoutSubtreeIfNeeded()
        view.displayIfNeeded()
        RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))
    }

    // The accent icon's sites all need a library session, which no fixture state holds; the player's
    // shuffle and repeat, the one place a fixture drew it, now mark their state with a plate. Render
    // one of those real sites so the pair stays exercised.
    let readerLink = NSHostingView(rootView: NavigationStack {
        DulcetReaderNavigationLink(title: "Albums", symbol: "square.stack", route: .section(.albums), identifier: "contrast.reader-link")
    }.onDulcetRegisteredContrastPairs { observed.formUnion($0) })
    readerLink.frame = NSRect(x: 0, y: 0, width: 320, height: 80)
    readerLink.layoutSubtreeIfNeeded()
    readerLink.displayIfNeeded()
    RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))

    // No fixture state selects a song: a selected row, without the keyboard, draws its own pairs.
    let selecting = DulcetPresentationStore(source: DulcetDeterministicDataSource())
    if let track = selecting.snapshot.albums.first?.tracks.first {
        selecting.songSelection.select(.init(song: track.id, index: 1)) {}
        let selectedRow = NSHostingView(rootView: DulcetTrackRow(track: track, showAlbum: true, index: 1, onActivate: {})
            .environment(selecting)
            .onDulcetRegisteredContrastPairs { observed.formUnion($0) })
        selectedRow.frame = NSRect(x: 0, y: 0, width: 480, height: 60)
        selectedRow.layoutSubtreeIfNeeded()
        selectedRow.displayIfNeeded()
        RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))
    }

    // Search's best matches need a reader's answer: a song's row on their plate draws both of its pairs.
    if let track = selecting.snapshot.albums.first?.tracks.first {
        let card = NSHostingView(rootView: DulcetMacSearchCard {
            DulcetTrackRow(track: track, showAlbum: true, index: 2, surface: .plate, onActivate: {})
        }
        .environment(selecting)
        .onDulcetRegisteredContrastPairs { observed.formUnion($0) })
        card.frame = NSRect(x: 0, y: 0, width: 480, height: 60)
        card.layoutSubtreeIfNeeded()
        card.displayIfNeeded()
        RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))
    }

    // A Listen Now card needs a library session too; render its caption, the artwork-tint pairs' site.
    let pickCaption = NSHostingView(rootView: DulcetListenNowPickCaption(title: "Album", subtitle: "Artist")
        .onDulcetRegisteredContrastPairs { observed.formUnion($0) })
    pickCaption.frame = NSRect(x: 0, y: 0, width: 320, height: 80)
    pickCaption.layoutSubtreeIfNeeded()
    pickCaption.displayIfNeeded()
    RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))

    #expect(observed == Set(DulcetRegisteredContrastPair.allCases))
}

@Test @MainActor
func contrastInstrumentRejectsNativeSecondaryOverWhite() throws {
    let sample = try renderedContrastSample(
        foreground: .secondary,
        backgroundLayers: [AnyShapeStyle(Color.white)],
        appearanceName: .aqua
    )

    #expect(sample.ratio < 4.5)
    print(
        "WCAG CONTRAST INSTRUMENT NEGATIVE CONTROL PASS pair=native-secondary/white "
            + "foreground=\(sample.foreground.hexRGB) background=\(sample.background.hexRGB) "
            + "ratio=\(String(format: "%.3f", sample.ratio)) minimum=4.5 rejected=true"
    )
}

@Test @MainActor
func contrastInstrumentRejectsLegacyCombinedSourceTagPairInBothAppearances() throws {
    for appearanceName in [NSAppearance.Name.aqua, .darkAqua] {
        let sample = try renderedContrastSample(
            foreground: .purple,
            backgroundLayers: [
                AnyShapeStyle(Color.dulcetWindow),
                AnyShapeStyle(Color.dulcetControl.opacity(0.52)),
                AnyShapeStyle(Color.purple.opacity(0.11)),
            ],
            appearanceName: appearanceName
        )

        #expect(sample.ratio < 4.5)
        print(
            "WCAG CONTRAST INSTRUMENT LEGACY TAG NEGATIVE CONTROL PASS "
                + "pair=combined-source-label/combined-source-tint "
                + "appearance=\(appearanceName.rawValue) "
                + "foreground=\(sample.foreground.hexRGB) background=\(sample.background.hexRGB) "
                + "ratio=\(String(format: "%.3f", sample.ratio)) minimum=4.5 rejected=true"
        )
    }
}
#endif

@MainActor
private final class PushingTestDataSource: DulcetDataSource {
    private var handler: (@MainActor (DulcetSnapshot) -> Void)?
    private(set) var currentSnapshot: DulcetSnapshot

    init(initialSnapshot: DulcetSnapshot) {
        currentSnapshot = initialSnapshot
    }

    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) {
        self.handler = handler
    }

    func send(_ action: DulcetPresentationAction) {}

    func publish(_ snapshot: DulcetSnapshot) {
        currentSnapshot = snapshot
        handler?(snapshot)
    }
}

#if os(macOS)
private struct RenderedContrastSample {
    let foreground: NSColor
    let background: NSColor

    var ratio: Double {
        contrastRatio(foreground, background)
    }
}

private struct RenderedContrastProbe: View {
    let foreground: Color
    let backgroundLayers: [AnyShapeStyle]

    var body: some View {
        ZStack {
            ForEach(backgroundLayers.indices, id: \.self) { index in
                Rectangle().fill(backgroundLayers[index])
            }
            Rectangle()
                .foregroundStyle(foreground)
                .frame(width: 24, height: 24)
        }
        .frame(width: 64, height: 64)
    }
}

@MainActor
private func renderedContrastSample(
    foreground: Color,
    backgroundLayers: [AnyShapeStyle],
    appearanceName: NSAppearance.Name
) throws -> RenderedContrastSample {
    let colorScheme: ColorScheme = appearanceName == .darkAqua ? .dark : .light
    let view = NSHostingView(rootView: RenderedContrastProbe(
        foreground: foreground,
        backgroundLayers: backgroundLayers
    ).environment(\.colorScheme, colorScheme))
    view.frame = NSRect(x: 0, y: 0, width: 64, height: 64)
    view.appearance = NSAppearance(named: appearanceName)
    view.layoutSubtreeIfNeeded()
    view.displayIfNeeded()

    let bitmap = try #require(view.bitmapImageRepForCachingDisplay(in: view.bounds))
    view.cacheDisplay(in: view.bounds, to: bitmap)
    let renderedForeground = try #require(bitmap.colorAt(
        x: bitmap.pixelsWide / 2,
        y: bitmap.pixelsHigh / 2
    ))
    let renderedBackground = try #require(bitmap.colorAt(x: 4, y: 4))
    return RenderedContrastSample(
        foreground: renderedForeground,
        background: renderedBackground
    )
}

private func contrastRatio(_ foreground: NSColor, _ background: NSColor) -> Double {
    let opaqueBackground = composite(background, over: .white)
    let opaqueForeground = composite(foreground, over: opaqueBackground)
    let lighter = max(relativeLuminance(opaqueForeground), relativeLuminance(opaqueBackground))
    let darker = min(relativeLuminance(opaqueForeground), relativeLuminance(opaqueBackground))
    return (lighter + 0.05) / (darker + 0.05)
}

private func composite(_ foreground: NSColor, over background: NSColor) -> NSColor {
    guard let foreground = foreground.usingColorSpace(.sRGB),
          let background = background.usingColorSpace(.sRGB) else {
        return foreground
    }
    let alpha = foreground.alphaComponent
    return NSColor(
        srgbRed: foreground.redComponent * alpha + background.redComponent * (1 - alpha),
        green: foreground.greenComponent * alpha + background.greenComponent * (1 - alpha),
        blue: foreground.blueComponent * alpha + background.blueComponent * (1 - alpha),
        alpha: 1
    )
}

private func relativeLuminance(_ color: NSColor) -> Double {
    guard let rgb = color.usingColorSpace(.sRGB) else { return 0 }
    func linear(_ component: CGFloat) -> Double {
        let value = Double(component)
        return value <= 0.04045
            ? value / 12.92
            : pow((value + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * linear(rgb.redComponent)
        + 0.7152 * linear(rgb.greenComponent)
        + 0.0722 * linear(rgb.blueComponent)
}

private extension NSColor {
    var hexRGB: String {
        guard let rgb = usingColorSpace(.sRGB) else { return "unavailable" }
        return String(
            format: "#%02X%02X%02X",
            Int((rgb.redComponent * 255).rounded()),
            Int((rgb.greenComponent * 255).rounded()),
            Int((rgb.blueComponent * 255).rounded())
        )
    }
}
#endif

// MARK: - Apple TV arrival focus

/// The engine's first placement on the bar leaves launch focus open for the section, including
/// when the section's control only appears later.
@Test @MainActor
func arrivalFocusStaysOpenForTheSectionWhileTheEngineHoldsItOnTheBar() {
    let focus = DulcetArrivalFocus()
    #expect(focus.pending)
    #expect(!focus.wantsSectionFocus, "nothing to take focus from before the bar holds it")
    focus.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    #expect(focus.pending)
    #expect(focus.wantsSectionFocus, "a late section control must be asked to take focus")
    // The claim lands: focus leaves the bar for the section's control.
    focus.sectionBarFocusChanged(wasOnBar: true, isOnBar: false)
    focus.sectionControlFocused()
    #expect(!focus.pending)
    // The person later moving up to the bar is theirs to keep.
    focus.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    #expect(!focus.wantsSectionFocus, "focus the person moved to the bar must not be taken back")
}

/// A section control that takes focus before the engine ever places it settles the launch, so a
/// later move to the bar is never mistaken for the engine's first pass.
@Test @MainActor
func arrivalFocusSettlesWhenASectionControlTakesItFirst() {
    let focus = DulcetArrivalFocus()
    focus.sectionControlFocused()
    focus.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    #expect(!focus.wantsSectionFocus)
}

/// Any move the person makes before the section's content arrives ends the claim.
@Test @MainActor
func arrivalFocusClosesOnEveryMoveThePersonMakes() {
    let alongTheBar = DulcetArrivalFocus()
    alongTheBar.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    alongTheBar.sectionBarFocusChanged(wasOnBar: true, isOnBar: true)
    #expect(!alongTheBar.wantsSectionFocus, "moving along the bar")

    let downOutOfTheBar = DulcetArrivalFocus()
    downOutOfTheBar.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    downOutOfTheBar.sectionBarFocusChanged(wasOnBar: true, isOnBar: false)
    downOutOfTheBar.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    #expect(!downOutOfTheBar.wantsSectionFocus, "leaving the bar, then coming back to it")

    let settled = DulcetArrivalFocus()
    settled.settle()
    settled.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    #expect(!settled.wantsSectionFocus, "the exit button")

    let chosen = DulcetArrivalFocus()
    chosen.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)
    chosen.sectionChosenOnBar(.search)
    chosen.sectionChanged(to: .search)
    #expect(!chosen.wantsSectionFocus, "a section chosen on the bar keeps focus on the bar")
}

/// The app changing section for itself -- a search result opening Now Playing -- takes away the
/// control that held focus, so the arriving section is asked to take it, not the bar.
@Test @MainActor
func arrivalFocusReopensWhenTheAppChangesSectionItself() {
    let focus = DulcetArrivalFocus()
    focus.sectionChosenOnBar(.search)
    focus.sectionChanged(to: .search)
    focus.sectionBarFocusChanged(wasOnBar: true, isOnBar: false)  // Down into the search field
    #expect(!focus.pending)
    focus.sectionChanged(to: .nowPlaying)
    #expect(focus.pending)
    focus.sectionBarFocusChanged(wasOnBar: false, isOnBar: true)  // the engine's fallback
    #expect(focus.wantsSectionFocus, "Now Playing must be asked to take focus from the bar")

    // A choice on the bar that changed nothing does not swallow the app's next change.
    let stale = DulcetArrivalFocus()
    stale.sectionChosenOnBar(.library)
    stale.sectionChanged(to: .nowPlaying)
    #expect(stale.pending)
}

@Test @MainActor
func nativeAutomaticTabRestorationDoesNotSettleArrival() {
    let focus = DulcetArrivalFocus()
    focus.sectionControlFocused()
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.wantsSectionFocus)
    focus.nativeFocusChanged(isOnBar: false, directional: false)
    #expect(!focus.wantsSectionFocus)
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.wantsSectionFocus)
}

/// Menu from a content control moves focus to the bar with no heading. Long after the claim
/// landed that is the person's, and the claim must not take focus back; right after it, it is
/// native restoration and the claim stays open.
@Test @MainActor
func theExitButtonLongAfterAClaimLeavesFocusOnTheBar() {
    var now = ContinuousClock.now
    let focus = DulcetArrivalFocus(clock: { now })
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    focus.sectionControlFocused()
    now = now.advanced(by: .milliseconds(300))
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.wantsSectionFocus, "restoration right after the claim keeps the claim open")
    focus.nativeFocusChanged(isOnBar: false, directional: false)
    focus.sectionControlFocused()
    now = now.advanced(by: DulcetArrivalFocus.restorationWindow + .milliseconds(100))
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(!focus.wantsSectionFocus, "the exit button must keep focus on the bar")
    // The app changing section for itself opens a new arrival.
    focus.sectionChanged(to: .nowPlaying)
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.wantsSectionFocus)
}

/// Listen Now's focus can land on a tile rather than on the control that claimed it, so the claim's
/// own binding never reports. The focus engine reporting focus in the section is the landing.
@Test @MainActor
func theExitButtonLeavesFocusOnTheBarWhereverTheClaimLanded() {
    var now = ContinuousClock.now
    let focus = DulcetArrivalFocus(clock: { now })
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    focus.nativeFocusChanged(isOnBar: false, directional: false)
    now = now.advanced(by: .milliseconds(300))
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.wantsSectionFocus, "restoration right after landing keeps the claim open")
    focus.nativeFocusChanged(isOnBar: false, directional: false)
    now = now.advanced(by: DulcetArrivalFocus.restorationWindow + .milliseconds(100))
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(!focus.wantsSectionFocus, "the exit button must keep focus on the bar")
}

@Test @MainActor
func nativeDirectionalInputSettlesArrivalUntilTheAppChangesSection() {
    let focus = DulcetArrivalFocus()
    focus.nativeFocusChanged(isOnBar: true, directional: true)
    #expect(!focus.wantsSectionFocus)
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(!focus.wantsSectionFocus)
    focus.sectionChanged(to: .nowPlaying)
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.wantsSectionFocus)
    focus.settle()
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(!focus.wantsSectionFocus)
}

/// Apple TV's Now Playing cover leaves the controls beside it on a 1080-point screen, and keeps
/// its size bounds at both ends.
@Test
func televisionArtworkIsSizedFromTheHeight() {
    #expect(DulcetNowPlayingView.televisionArtworkSize(height: 791) < 791 - 2 * DulcetSpacing.xl)
    #expect(DulcetNowPlayingView.televisionArtworkSize(height: 2_000) == 640)
    #expect(DulcetNowPlayingView.televisionArtworkSize(height: 300) == 280)
}

@Test @MainActor func arrivalFocusFollowsTheFirstShelfOnlyUntilThePersonMovesFocus() {
    let arrival = DulcetArrivalFocus()
    arrival.sectionChanged(to: .listenNow)
    #expect(arrival.focusIsStillTheApps)
    // Focus landing on a tile closes arrival but leaves it the app's to place.
    arrival.nativeFocusChanged(isOnBar: false, directional: false)
    arrival.sectionControlFocused()
    #expect(!arrival.pending)
    #expect(arrival.focusIsStillTheApps)
    arrival.nativeFocusChanged(isOnBar: false, directional: true)
    #expect(!arrival.focusIsStillTheApps)
    arrival.sectionChanged(to: .library)
    arrival.settle()
    #expect(!arrival.focusIsStillTheApps)
}

/// A search result on Apple TV starts playback and takes its own tile away. Focus then falls to the
/// bar's old section, which must not undo the app's move to the player; a person's later choice must.
@Test @MainActor
func arrivalFocusRefusesTheBarsOldSectionUntilThePersonMovesFocus() {
    let focus = DulcetArrivalFocus()
    focus.nativeFocusChanged(isOnBar: false, directional: true)
    #expect(!focus.isFocusRestoration(requesting: .library, showing: .search), "the person is on the content")
    focus.sectionChanged(to: .nowPlaying)
    focus.nativeFocusChanged(isOnBar: true, directional: false)
    #expect(focus.isFocusRestoration(requesting: .search, showing: .nowPlaying))
    #expect(!focus.isFocusRestoration(requesting: .nowPlaying, showing: .nowPlaying))
    focus.nativeFocusChanged(isOnBar: true, directional: true)
    #expect(!focus.isFocusRestoration(requesting: .search, showing: .nowPlaying), "a direction press is the person's")
}
