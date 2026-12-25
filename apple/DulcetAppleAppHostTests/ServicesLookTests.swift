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
    var services = DulcetStreamingPage(connections: [.init(id: "a", service: "apple_music", account: nil, isOwn: true, isWorking: true)], available: ["apple_music", "spotify", "tidal", "deezer", "qobuz", "soundcloud"], more: ["bandcamp", "yandex_music"], kinds: [
        .init(service: "apple_music", name: "Apple Music", color: "#FA2E4A", needs: "Needs a subscription", isTried: true, symbolID: "service-apple_music"),
        .init(service: "spotify", name: "Spotify", color: "#1FD661", needs: "Needs Premium", isTried: false, symbolID: "service-spotify"),
        .init(service: "tidal", name: "TIDAL", color: "#000000", needs: "Needs a subscription", isTried: false, symbolID: "service-tidal"),
        .init(service: "deezer", name: "Deezer", color: "#A238FF", needs: "Needs Premium", isTried: false, symbolID: "service-deezer"),
        .init(service: "qobuz", name: "Qobuz", color: "#000000", needs: "Needs a subscription", isTried: false, symbolID: "service-qobuz"),
        .init(service: "soundcloud", name: "SoundCloud", color: "#FF5500", needs: nil, isTried: true, symbolID: "service-soundcloud"),
        .init(service: "bandcamp", name: "Bandcamp", color: "#1DA0C3", needs: nil, isTried: false, symbolID: "service-bandcamp"),
        .init(service: "yandex_music", name: "Yandex Music", color: "#FF5C28", needs: "Needs a subscription", isTried: false, symbolID: "service-yandex_music"),
    ])
    func readStreamingServices() async -> DulcetStreamingPage? { services }
    func orderStreamingServices(_ ids: [String]) async -> DulcetStreamingPage? { services }
    func disconnectStreamingService(_ id: String) async -> DulcetStreamingPage? { services }
    func callStreamingStep(_ call: DulcetStreamingCall) async -> DulcetStreamingStep? { step }
    var step: DulcetStreamingStep?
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
final class ServicesLookTests: XCTestCase {
    private func shoot(_ name: String, style: UIUserInterfaceStyle = .light, text: UIContentSizeCategory = .large, step: DulcetStreamingStep? = nil) async throws {
        let app = LookRadioApp()
        app.reader.step = step
        app.reader.connections.last?(DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
        try await Task.sleep(for: .seconds(1))
        let services = try XCTUnwrap(app.session.streamingServices)
        await services.refresh()
        let controller = UIHostingController(rootView: NavigationStack { DulcetStreamingServicesPage(services: services, isSheet: true) }.environment(app.store).tint(.dulcetAccent))
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = UIWindow(windowScene: try XCTUnwrap(scene, "no scene to draw in"))
        window.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        window.overrideUserInterfaceStyle = style
        window.traitOverrides.preferredContentSizeCategory = text
        window.rootViewController = controller
        window.makeKeyAndVisible()
        try await Task.sleep(for: .seconds(1))
        if let step { services.connect(step.service) }
        try await Task.sleep(for: .seconds(2))
        let format = UIGraphicsImageRendererFormat(); format.scale = 2
        let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: true) }
        let attachment = XCTAttachment(image: image); attachment.name = name; attachment.lifetime = .keepAlways
        add(attachment)
        window.isHidden = true
    }

    func testTheList() async throws {
        try await shoot("services")
        try await shoot("services-dark", style: .dark)
        try await shoot("services-ax", text: .accessibilityLarge)
        try await shoot("services-xxxl", text: .extraExtraExtraLarge)
    }

    func testSpotifysSteps() async throws {
        let key = DulcetStreamingStep(id: "s", service: "spotify", kind: .form, title: "Your Spotify Key",
            text: "Spotify gives everyone with Premium a key of their own. Choose Generate API Key on its page, copy the key and paste it here. By connecting you accept Spotify's terms for it.",
            url: nil, code: nil, developerToken: nil, progress: nil, error: nil,
            fields: [.init(id: "k", kind: .secret, label: "API key", help: nil, link: URL(string: "https://developer.spotify.com/dashboard/soloist"), linkTitle: "Get the Key",
                           isRequired: true, isAdvanced: false, value: nil, error: nil, options: [])])
        try await shoot("key", step: key)
        try await shoot("key-dark", style: .dark, step: key)
        try await shoot("key-ax", text: .accessibilityLarge, step: key)
        try await shoot("pair", step: .init(id: "s", service: "spotify", kind: .wait, title: "Choose the Player in Spotify", text: "Open Spotify on this phone, play a song, tap the devices button and choose Music Assistant Pairing.",
            url: nil, code: nil, developerToken: nil, progress: nil, error: nil, fields: []))
    }
}
#endif
