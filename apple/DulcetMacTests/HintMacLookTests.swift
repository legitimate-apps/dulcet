import AppKit
import SwiftUI
import XCTest
@testable import DulcetKit

@MainActor
private final class MacPlaying: DulcetDataSource {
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
final class HintMacLookTests: XCTestCase {
    private func shoot(_ name: String, player: Bool, dark: Bool = false, size: CGSize = CGSize(width: 1180, height: 760)) async throws {
        let store = player ? DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .nowPlaying)) : DulcetPresentationStore(source: MacPlaying())
        let window = NSWindow(contentRect: CGRect(origin: CGPoint(x: 40, y: 40), size: size), styleMask: [.titled, .closable, .resizable, .fullSizeContentView], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.appearance = NSAppearance(named: dark ? .darkAqua : .aqua)
        window.contentView = NSHostingView(rootView: DulcetRootView(store: store))
        window.setContentSize(size)
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
        try await Task.sleep(for: .seconds(3))
        store.serviceHint.look((1...3).map { DulcetStationFinds.Song(id: "find-\($0 * 7)", title: "S", artist: "A", artworkID: nil, isPlayable: false) }, offered: ["apple_music", "spotify", "tidal", "soundcloud"])
        try await Task.sleep(for: .seconds(2))
        // The window as the screen shows it, materials included; the call is only hidden from newer SDKs.
        typealias Shot = @convention(c) (CGRect, UInt32, UInt32, UInt32) -> Unmanaged<CGImage>?
        let symbol = try XCTUnwrap(dlsym(UnsafeMutableRawPointer(bitPattern: -2), "CGWindowListCreateImage"))
        let taken = unsafeBitCast(symbol, to: Shot.self)(.null, 8, UInt32(window.windowNumber), 1 | 16)?.takeRetainedValue()
        let image: NSImage
        if let taken { image = NSImage(cgImage: taken, size: .zero) } else {
            let view = try XCTUnwrap(window.contentView), rep = try XCTUnwrap(view.bitmapImageRepForCachingDisplay(in: view.bounds))
            view.cacheDisplay(in: view.bounds, to: rep); image = NSImage(size: view.bounds.size); image.addRepresentation(rep); print("LOOK drawn, not taken: \(name)")
        }
        let attachment = XCTAttachment(image: image); attachment.name = name; attachment.lifetime = .keepAlways
        add(attachment)
        window.close()
    }

    func testTheMac() async throws {
        try await shoot("page", player: false)
        try await shoot("page-dark", player: false, dark: true)
        try await shoot("page-small", player: false, size: CGSize(width: 820, height: 560))
        try await shoot("player", player: true)
        try await shoot("player-dark", player: true, dark: true)
        try await shoot("player-small", player: true, size: CGSize(width: 820, height: 560))
    }
}
