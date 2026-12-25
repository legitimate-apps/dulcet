#if os(iOS)
import SwiftUI
import UIKit
import XCTest
@testable import DulcetKit

/// Home with a song playing and the player closed.
@MainActor
private final class HomePlaying: DulcetDataSource {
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
final class CardLookTests: XCTestCase {
    private let songs = (1...3).map { DulcetStationFinds.Song(id: "find-\($0 * 7)", title: "S", artist: "A", artworkID: nil, isPlayable: false) }

    private func shoot(_ name: String, player: Bool, size: CGSize = CGSize(width: 402, height: 874), style: UIUserInterfaceStyle = .light,
                       text: UIContentSizeCategory = .large, covers: Int = 3, offered: [String] = ["apple_music", "spotify", "tidal", "soundcloud"]) async throws {
        let store = player ? DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .nowPlaying)) : DulcetPresentationStore(source: HomePlaying())
        let root: AnyView = player
            ? AnyView(DulcetNowPlayingSheet(store: store, onClose: {}).environment(store))
            : AnyView(DulcetRootView(store: store))
        let controller = UIHostingController(rootView: root)
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = UIWindow(windowScene: try XCTUnwrap(scene, "no scene to draw in"))
        window.frame = CGRect(origin: .zero, size: size)
        window.overrideUserInterfaceStyle = style
        window.traitOverrides.preferredContentSizeCategory = text
        window.rootViewController = controller
        window.makeKeyAndVisible()
        try await Task.sleep(for: .seconds(1))
        store.serviceHint.look(Array(songs.prefix(covers)), offered: offered)
        try await Task.sleep(for: .seconds(2))
        let format = UIGraphicsImageRendererFormat(); format.scale = 2
        let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: true) }
        let attachment = XCTAttachment(image: image); attachment.name = name; attachment.lifetime = .keepAlways
        add(attachment)
        window.isHidden = true
    }

    private let small = CGSize(width: 375, height: 667), large = CGSize(width: 440, height: 956)

    func testOnTheCover() async throws {
        try await shoot("player", player: true)
        try await shoot("player-se", player: true, size: small)
        try await shoot("player-max", player: true, size: large)
        try await shoot("player-xxxl", player: true, text: .extraExtraExtraLarge)
        try await shoot("player-ax3", player: true, text: .accessibilityExtraLarge)
        try await shoot("player-se-ax3", player: true, size: small, text: .accessibilityExtraLarge)
        try await shoot("player-no-covers", player: true, covers: 0, offered: ["apple_music", "soundcloud"])
    }

    func testAboveTheSmallPlayer() async throws {
        try await shoot("page", player: false)
        try await shoot("page-dark", player: false, style: .dark)
        try await shoot("page-se", player: false, size: small)
        try await shoot("page-max", player: false, size: large)
        try await shoot("page-xxxl", player: false, text: .extraExtraExtraLarge)
        try await shoot("page-ax3", player: false, text: .accessibilityExtraLarge)
        try await shoot("page-no-covers", player: false, covers: 0, offered: ["soundcloud"])
    }
}
#endif
