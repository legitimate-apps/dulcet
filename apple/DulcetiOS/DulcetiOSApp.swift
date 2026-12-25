import DulcetKit
import Foundation
import SwiftUI
import UIKit
import CarPlay
import Intents

/// Gives Command-F to the app's Search shortcut. UIKit's standard menu claims Command-F for
/// Find, which Dulcet does not offer, and that claim wins over a shortcut declared in SwiftUI --
/// so pressing it did nothing at all. Removing the unused Find menu leaves the key to Search.
final class DulcetiOSAppDelegate: UIResponder, UIApplicationDelegate {
    func application(_ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession, options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        if connectingSceneSession.role == .carTemplateApplication {
            configuration.sceneClass = CPTemplateApplicationScene.self
            configuration.delegateClass = DulcetCarPlaySceneDelegate.self
        }
        return configuration
    }

    private let siri = DulcetSiriKitHandler()

    func application(_ application: UIApplication, handlerFor intent: INIntent) -> Any? {
        intent is INPlayMediaIntent ? siri : nil
    }

    override func buildMenu(with builder: any UIMenuBuilder) {
        super.buildMenu(with: builder)
        guard builder.system == .main else { return }
        builder.remove(menu: .find)
    }
}

@main
struct DulcetiOSApp: App {
    @UIApplicationDelegateAdaptor(DulcetiOSAppDelegate.self) private var appDelegate
    @State private var presentation: DulcetPresentationStore
    private let downloadController: DulcetCoreDownloadController?
#if DEBUG && DULCET_SIGNED_IPAD_PROOF
    @State private var signedIPadProbe: DulcetSignedIPadAccountProbe?
#endif
#if DEBUG
    @State private var scrobbleDeliveryMarker: DulcetDebugScrobbleDeliveryMarker?
    @State private var downloadHandoff: DulcetDebugDownloadHandoff?
#endif

    init() {
#if DEBUG
        let arguments = ProcessInfo.processInfo.arguments
        if arguments.contains("-dulcet-account-connect-layout-fixture") {
            // A track named here fails the first time it is played and plays on Try Again, so a
            // UI proof can reach the failed-track surface without a server that misbehaves.
            let failingTrack = Self.launchArgumentValue("-dulcet-layout-fixture-fail-track", in: arguments)
            let fixtureAutoplay = arguments.contains("-dulcet-layout-fixture-autoplay")
            let source = DulcetDeterministicDataSource(
                initialState: arguments.contains("-dulcet-layout-fixture-connected") ? .accountConnected : .accountConnectIdle,
                failingTrackTitles: failingTrack.map { [$0] } ?? [],
                // Up Next's gesture proofs need a queue with entry identities.
                queueEditingEnabled: arguments.contains("-dulcet-layout-fixture-editable-queue"),
                autoplayEnabled: fixtureAutoplay
            )
            let store = DulcetPresentationStore(source: source)
            if fixtureAutoplay {
                store.listeningSetting = source
            }
            store.support = DulcetAppleProduction.makeSupport()
            _presentation = State(initialValue: store)
            downloadController = nil
            return
        }

#if DULCET_SIGNED_IPAD_PROOF
        let signedProbe = DulcetSignedIPadAccountProbe()
        _signedIPadProbe = State(initialValue: signedProbe)
#endif
        let composition = DulcetAppleProduction.makeIOSComposition()
        let presentation = composition.store
        downloadController = composition.downloads
        _downloadHandoff = State(initialValue: DulcetDebugDownloadHandoff.start(
            controller: composition.downloads,
            store: presentation
        ))
        if arguments.contains(DulcetDebugScrobbleDeliveryMarker.launchArgument) {
            let marker = DulcetDebugScrobbleDeliveryMarker()
            composition.playbackController.setScrobbleDeliveryHandler { report in
                marker.record(report)
            }
            _scrobbleDeliveryMarker = State(initialValue: marker)
        }
        // 🚨 DISPOSABLE CANARY CREDENTIALS ONLY. Never point this at a real server.
        //
        // Launch arguments are not secret: xcodebuild echoes them, XCUITest records
        // `app.launchArguments` in its transcript, and CI uploads that transcript as a public
        // artifact on a failing run. The password passed here therefore ends up in a log someone
        // may later attach to an issue.
        //
        // That is acceptable for the conformance environment, whose credential is a published
        // constant for a server destroyed with the runner. It is NOT acceptable for a personal or
        // production instance, and this hook must never be used against one -- which is also why
        // it is compiled out entirely below.
        let debugConnectAccount = arguments.contains("-dulcet-debug-connect-account")
        if debugConnectAccount || arguments.contains("-dulcet-debug-prefill-account"),
           let serverURL = Self.launchArgumentValue(
               "-dulcet-debug-account-server-url",
               in: arguments
           ),
           let username = Self.launchArgumentValue(
               "-dulcet-debug-account-username",
               in: arguments
           ),
           let password = Self.launchArgumentValue(
               "-dulcet-debug-account-password",
               in: arguments
           ) {
            if arguments.contains("-dulcet-debug-add-account") { presentation.addServer() }
            presentation.accountServerURL = serverURL
            presentation.accountUsername = username
            presentation.accountPassword = password
            presentation.accountAllowLocalHTTP = serverURL.lowercased().hasPrefix("http://")
            // Prefill leaves the production connector idle until the visible Connect action
            // is activated; connection proofs can start their request deadline after launch.
            if debugConnectAccount { presentation.submitAccountConnection() }
        }
        // Opens on a place, for screen captures: the simulator takes no synthetic taps.
        if let place = Self.launchArgumentValue("-dulcet-debug-destination", in: arguments)
            .flatMap(DulcetSidebarDestination.init(rawValue:)) {
            presentation.navigate(to: place)
        }
        _presentation = State(initialValue: presentation)
#if DULCET_SIGNED_IPAD_PROOF
        signedProbe.observe(presentation)
#endif
#else
        let composition = DulcetAppleProduction.makeIOSComposition()
        _presentation = State(initialValue: composition.store)
        downloadController = composition.downloads
#endif
    }

#if DEBUG
    private static func launchArgumentValue(
        _ flag: String,
        in arguments: [String]
    ) -> String? {
        guard let flagIndex = arguments.firstIndex(of: flag),
              arguments.indices.contains(flagIndex + 1) else { return nil }
        let value = arguments[flagIndex + 1].trimmingCharacters(in: .whitespacesAndNewlines)
        return value.isEmpty ? nil : value
    }
#endif

    var body: some Scene {
        WindowGroup {
            DulcetRootView(store: presentation)
#if DEBUG && DULCET_SIGNED_IPAD_PROOF
                .overlay(alignment: .bottom) {
                    if let signedIPadProbe {
                        Text(signedIPadProbe.text).font(.caption2.monospaced())
                            .allowsHitTesting(false)
                            .accessibilityIdentifier(DulcetSignedIPadAccountProbe.markerID)
                    }
                }
#endif
#if DEBUG
                .overlay(alignment: .top) {
                    if let scrobbleDeliveryMarker {
                        Text(scrobbleDeliveryMarker.text)
                            .font(.caption2.monospaced())
                            .padding(.horizontal, 6)
                            .background(.thinMaterial, in: Capsule())
                            // Read-only evidence: it must never swallow a tap the proof
                            // aims at whatever sits under the top edge.
                            .allowsHitTesting(false)
                            .accessibilityIdentifier(
                                DulcetDebugScrobbleDeliveryMarker.accessibilityIdentifier
                            )
                    }
                }
                .overlay(alignment: .top) {
                    if let downloadHandoff {
                        DulcetDebugDownloadHandoffOverlay(probe: downloadHandoff)
                    }
                }
#endif
        }
        .backgroundTask(.urlSession(
            DulcetCoreDownloadController.productionBackgroundSessionIdentifier
        )) {
#if DEBUG
            DulcetDebugDownloadHandoff.recordBackgroundEvents()
#endif
            await downloadController?.handleBackgroundSessionEvents()
        }
    }
}
