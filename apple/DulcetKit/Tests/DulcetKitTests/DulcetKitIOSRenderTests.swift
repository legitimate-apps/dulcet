#if os(iOS)
import SwiftUI
import Testing
import UIKit
@testable import DulcetKit

@Test @MainActor
func accountConnectRootLoadsForIOS() {
    let store = DulcetPresentationStore(
        source: DulcetDeterministicDataSource(initialState: .accountConnectIdle)
    )
    let controller = UIHostingController(rootView: DulcetRootView(store: store))
    let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 393, height: 852))
    window.rootViewController = controller
    window.makeKeyAndVisible()
    controller.loadViewIfNeeded()
    controller.view.frame = CGRect(x: 0, y: 0, width: 393, height: 852)
    controller.view.layoutIfNeeded()

    // Account leaves the content tabs. The fixture supplies Library data while
    // preserving the shell's Listen Now selection, just as a live account does.
    #expect(store.selectedDestination == .listenNow)
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(controller.view.bounds.size == CGSize(width: 393, height: 852))
    #expect(controller.view.window === window)
    #expect(window.rootViewController === controller)
    window.isHidden = true
}

@Test @MainActor
func libraryRefreshStatusLeavesRoomForContentAtLargestText() {
    let library = DulcetMyLibrarySnapshot(availability: .available, syncState: "cached", error: .serverBusy)
    let status = DulcetMyLibraryStatusLines(library: library, onRetry: {})
        .dynamicTypeSize(.accessibility5)
    let controller = UIHostingController(rootView: status)
    controller.loadViewIfNeeded()
    let size = controller.sizeThatFits(in: CGSize(width: 402, height: 874))
    // The regression filled most of the phone with a wrapped heading beside Retry.
    // Both remain full-size and readable while leaving the majority for the destination.
    #expect(size.height > 44)
    #expect(size.height < 220)
}

@Test
func adaptiveIOSAccentResolvesForLightAndDarkAppearances() {
    let light = DulcetContrastColor.accent.resolvedColor(
        with: UITraitCollection(userInterfaceStyle: .light)
    )
    let dark = DulcetContrastColor.accent.resolvedColor(
        with: UITraitCollection(userInterfaceStyle: .dark)
    )

    #expect(light != dark)
}

@Test @MainActor
func songRowSurfacesMountInsideListCollectionViewsOnIOS() throws {
    let source = DulcetDeterministicDataSource(initialState: .albumDetailMultiDisc)
    let store = DulcetPresentationStore(source: source)
    let album = try #require(store.snapshot.selectedAlbum ?? store.snapshot.albums.first)

    func containsCollectionView(_ root: UIView) -> Bool {
        if root is UICollectionView { return true }
        return root.subviews.contains(where: containsCollectionView)
    }

    let albumDetail = DulcetAlbumDetailView(album: album).environment(store)
    let albumController = UIHostingController(rootView: albumDetail)
    let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 393, height: 852))
    window.rootViewController = albumController
    window.makeKeyAndVisible()
    albumController.loadViewIfNeeded()
    albumController.view.frame = window.bounds
    albumController.view.layoutIfNeeded()
    #expect(containsCollectionView(albumController.view))

    let searchSource = DulcetDeterministicDataSource(initialState: .searchResults)
    let searchStore = DulcetPresentationStore(source: searchSource)
    let searchView = DulcetSearchView(
        snapshot: searchStore.snapshot,
        searchQuery: .constant(searchStore.searchQuery),
        onLoadMore: { _ in },
        onRetry: {},
        onActivateResult: { _ in }
    ).environment(searchStore)
    let searchController = UIHostingController(rootView: searchView)
    window.rootViewController = searchController
    searchController.loadViewIfNeeded()
    searchController.view.frame = window.bounds
    searchController.view.layoutIfNeeded()
    #expect(containsCollectionView(searchController.view))
    window.isHidden = true
}

/// The player's words are white over every cover, so once it fills the window the status bar is
/// light by its own word and not by the system's reading of the cover.
@Test @MainActor
func playerAnswersForTheStatusBarOnceItFillsTheWindow() {
    let host = DulcetPlayerHost(rootView: AnyView(NavigationStack { Color.black }))
    #expect(host.modalPresentationCapturesStatusBarAppearance)
    #expect(host.childForStatusBarStyle == nil)
    #expect(host.preferredStatusBarStyle == .default)
    host.fillsWindow = true
    #expect(host.preferredStatusBarStyle == .lightContent)
}
#endif
