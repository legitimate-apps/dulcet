#if os(iOS)
import Intents
import SwiftUI

/// Lets somebody allow Siri before they first ask it for music, which is often in the car. Once answered, the choice is changed in the Settings app.
struct DulcetSiriRow: View {
    /// Whether this app was signed with the Siri right. Without it the first call to `INPreferences` ends the app. iOS has no public
    /// call that says so, but the signature at the end of the executable holds the rights as text (in the simulator a section does).
    static let isAllowedToAsk: Bool = {
        guard let file = Bundle.main.executableURL, var bytes = try? Data(contentsOf: file, options: .alwaysMapped) else { return false }
#if !targetEnvironment(simulator)
        // The signature takes less than a hundredth of the file; reading all of it would hold the page up where the right is missing.
        bytes = bytes.suffix(4 << 20)
#endif
        // Joined while running, so that the search can't find its own words.
        let right = ["<key>", "com.apple.developer.siri", "</key>"].joined()
        return bytes.range(of: Data(right.utf8), options: .backwards) != nil
    }()

    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @State private var status = INPreferences.siriAuthorizationStatus()

    var body: some View {
        Button {
            if status == .notDetermined {
                // The answer arrives on a queue of the system's own.
                INPreferences.requestSiriAuthorization { @Sendable answer in
                    Task { @MainActor in status = answer }
                }
            } else if let settings = URL(string: UIApplication.openSettingsURLString) {
                openURL(settings)
            }
        } label: {
            LabeledContent(DulcetStrings.siri, value: status == .authorized ? DulcetStrings.controlOn : DulcetStrings.controlOff)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("dulcet.siri")
        .onChange(of: scenePhase) { status = INPreferences.siriAuthorizationStatus() }
    }
}
#endif
