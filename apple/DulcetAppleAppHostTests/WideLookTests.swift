#if os(iOS)
import SwiftUI
import UIKit
import XCTest
@testable import DulcetKit

/// Home with a song playing and the player closed.
@MainActor
private final class WidePlaying: DulcetDataSource {
    let currentSnapshot: DulcetSnapshot
    init() {
        var home = DulcetDeterministicFixture().snapshot(for: .libraryBrowse)
        home.nowPlaying = DulcetDeterministicFixture().snapshot(for: .nowPlaying).nowPlaying
        currentSnapshot = home
    }
    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) {}
    func send(_ action: DulcetPresentationAction) {}
}

@MainActor
final class WideLookTests: XCTestCase {
    private func shoot(_ name: String, player: Bool, style: UIUserInterfaceStyle = .light, size: CGSize? = nil, text: UIContentSizeCategory = .large) async throws {
        let store = player ? DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .nowPlaying)) : DulcetPresentationStore(source: WidePlaying())
        let root: AnyView = player ? AnyView(DulcetNowPlayingSheet(store: store, presentation: .fullScreen, onClose: {}).environment(store)) : AnyView(DulcetRootView(store: store))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first, "no scene to draw in")
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(origin: .zero, size: size ?? scene.coordinateSpace.bounds.size)
        window.overrideUserInterfaceStyle = style
        window.traitOverrides.preferredContentSizeCategory = text
        window.rootViewController = UIHostingController(rootView: root)
        window.makeKeyAndVisible()
        try await Task.sleep(for: .seconds(2))
        store.serviceHint.look((1...3).map { DulcetStationFinds.Song(id: "find-\($0 * 7)", title: "S", artist: "A", artworkID: nil, isPlayable: false) }, offered: ["apple_music", "spotify", "tidal", "soundcloud"])
        try await Task.sleep(for: .seconds(2))
        let format = UIGraphicsImageRendererFormat(); format.scale = 1
        let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: true) }
        let attachment = XCTAttachment(image: image); attachment.name = name; attachment.lifetime = .keepAlways
        add(attachment)
        window.isHidden = true
    }

    func testThePad() async throws {
        let bounds = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first).coordinateSpace.bounds.size
        let turned = CGSize(width: bounds.height, height: bounds.width)
        try await shoot("page", player: false)
        try await shoot("page-dark", player: false, style: .dark)
        try await shoot("page-turned", player: false, size: turned)
        try await shoot("player", player: true)
        try await shoot("player-turned", player: true, size: turned)
        try await shoot("player-ax", player: true, text: .accessibilityLarge)
    }
}
#endif
