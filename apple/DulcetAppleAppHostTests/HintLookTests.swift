#if os(iOS)
import SwiftUI
import UIKit
import XCTest
@testable import DulcetKit

private let server = "look"

@MainActor
private final class LookCancel: DulcetLibraryReaderCancellable, DulcetAccountConnectOperation {
    func cancel() {}
}

/// A reader whose station starts wait until the test answers them.
private final class LookRadioReader: DulcetLibraryReading, DulcetRadioReading, DulcetStreamingConnecting {
    var services = DulcetStreamingPage(connections: [], available: ["apple_music", "spotify", "tidal", "soundcloud"])
    func readStreamingServices() async -> DulcetStreamingPage? { services }
    func orderStreamingServices(_ ids: [String]) async -> DulcetStreamingPage? { services }
    func disconnectStreamingService(_ id: String) async -> DulcetStreamingPage? { services }
    func callStreamingStep(_ call: DulcetStreamingCall) async -> DulcetStreamingStep? { nil }
    func sendPlayedElsewhere(_ artists: [String: Double], songs: [DulcetPlayedElsewhere.Loved]) async -> Bool { true }
    func readStationFinds(_ station: String) async -> DulcetStationFinds? { nil }
    var streamingNotesKey: String { "look" }

    private(set) var held: [(DulcetRadioOutcome<DulcetRadioStart>) -> Void] = []
    private(set) var asked: [DulcetRadioStation] = []

    func answer(_ start: DulcetRadioStart) {
        let answers = held
        held = []
        answers.forEach { $0(.answered(start)) }
    }

    func cachedRadioPage(_ completion: @escaping @MainActor ([DulcetRadioSection]?) -> Void) -> any DulcetLibraryReaderCancellable { LookCancel() }
    private(set) var pages: [@MainActor (DulcetRadioOutcome<[DulcetRadioSection]>) -> Void] = []
    func radioPage(_ completion: @escaping @MainActor (DulcetRadioOutcome<[DulcetRadioSection]>) -> Void)
        -> any DulcetLibraryReaderCancellable {
        pages.append(completion)
        return LookCancel()
    }
    func startStation(_ station: DulcetRadioStation, count: Int,
                      _ completion: @escaping @MainActor (DulcetRadioOutcome<DulcetRadioStart>) -> Void) -> any DulcetLibraryReaderCancellable {
        asked.append(station)
        held.append { completion($0) }
        return LookCancel()
    }

    func subscribeWindow(_ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void)
        -> any DulcetLibraryWindowSubscribing { fatalError("unused") }
    func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void)
        -> any DulcetLibrarySearchSubscribing { fatalError("unused") }
    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { false }
    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { false }
    func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void)
        -> any DulcetLibraryReaderCancellable { LookCancel() }
    func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void)
        -> any DulcetLibraryReaderCancellable { LookCancel() }
    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        connections.append(completion)
        return LookCancel()
    }
    private(set) var connections: [@MainActor (DulcetReaderConnection) -> Void] = []
    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        connections.append(completion)
        return LookCancel()
    }
    func setOnline(_ reachable: Bool) {}
    func setForeground(_ foreground: Bool) {}
    func setNetworkConstrained(_ constrained: Bool) {}
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { LookCancel() }
    func close(completion: @escaping @MainActor () -> Void) { Task { @MainActor in completion() } }
}

@MainActor
private final class LookRadioReaderFactory: DulcetLibraryReaderMaking {
    let reader: LookRadioReader
    init(_ reader: LookRadioReader) { self.reader = reader }
    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { reader }
}

@MainActor
private final class LookRadioReachability: DulcetReachabilityMonitoring {
    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) { handler(true, false, false) }
    func stop() {}
}

@MainActor
private final class LookRadioConnector: DulcetAccountConnecting {
    func connect(_ request: DulcetAccountConnectRequest, completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void)
        -> any DulcetAccountConnectOperation {
        completion(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL)))
        return LookCancel()
    }
}

@MainActor
private struct LookRadioApp {
    let reader = LookRadioReader()
    let session: DulcetLibrarySession
    let store: DulcetPresentationStore

    init() {
        session = DulcetLibrarySession(factory: LookRadioReaderFactory(reader), reachability: LookRadioReachability(), unreachableGrace: .zero)
        let source = DulcetAccountDataSource(connector: LookRadioConnector(), credentialStore: nil,
                                             providerInstanceIDFactory: { server }, librarySession: session)
        store = DulcetPresentationStore(source: source)
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "listener"
        store.accountPassword = "fixture-password"
        store.submitAccountConnection()
    }
}

@MainActor
final class HintLookTests: XCTestCase {
    private func station(_ id: String, _ title: String, _ kind: String) -> DulcetRadioStation {
        DulcetRadioStation(id: id, title: title, kind: kind, source: "server", artworkKey: nil, artistID: nil, queueTitle: title)
    }

    private func shoot(_ name: String, style: UIUserInterfaceStyle = .light, text: UIContentSizeCategory = .large, width: CGFloat = 402, newcomer: Bool = false, connects: Bool = false) async throws {
        let app = LookRadioApp()
        app.reader.connections.last?(DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
        let controller = UIHostingController(rootView: NavigationStack { DulcetRadioView() }.environment(app.store))
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = UIWindow(windowScene: try XCTUnwrap(scene, "no scene to draw in"))
        window.frame = CGRect(x: 0, y: 0, width: width, height: 700)
        window.overrideUserInterfaceStyle = style
        window.traitOverrides.preferredContentSizeCategory = text
        window.rootViewController = controller
        window.makeKeyAndVisible()
        try await Task.sleep(for: .seconds(1))
        var sections = [
            DulcetRadioSection(id: "genres", title: "Stations by Genre", stations: [station("genre:rock", "Rock", "genre"), station("genre:pop", "Pop", "genre"), station("genre:indie", "Indie", "genre")]),
            DulcetRadioSection(id: "decades", title: "Stations by Decade", stations: [station("decade:2010", "2010s", "decade"), station("decade:2000", "2000s", "decade")]),
        ]
        if !newcomer { sections.insert(DulcetRadioSection(id: "yours", title: "Made for You", stations: [station("you", "Your Station", "you"), station("unheard", "Unheard", "unheard")]), at: 0) }
        app.reader.pages.forEach { $0(.answered(sections)) }
        try await Task.sleep(for: .seconds(2))
        print("LOOK \(name) offered \(app.session.streamingServices?.isOffered ?? false) pages \(app.reader.pages.count) online \(app.session.isOnline) scene \(scene != nil)")
        if connects {
            app.reader.services = DulcetStreamingPage(connections: [.init(id: "a", service: "apple_music", account: nil, isOwn: true, isWorking: true)], available: app.reader.services.available)
            await app.session.streamingServices?.refresh()
            try await Task.sleep(for: .seconds(1))
        }
        let format = UIGraphicsImageRendererFormat(); format.scale = 2
        let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: true) }
        let attachment = XCTAttachment(image: image); attachment.name = name; attachment.lifetime = .keepAlways
        add(attachment)
        window.isHidden = true
    }

    func testRadioWithoutAService() async throws {
        try await shoot("radio-light")
        try await shoot("radio-dark", style: .dark)
        try await shoot("radio-large", text: .accessibilityExtraExtraExtraLarge)
        try await shoot("radio-small-phone", text: .extraExtraExtraLarge, width: 375)
        try await shoot("radio-newcomer", newcomer: true)
        try await shoot("radio-just-connected", connects: true)
    }
}
#endif
