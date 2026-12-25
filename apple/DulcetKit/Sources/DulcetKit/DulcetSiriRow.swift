#if os(iOS)
import Intents
import SwiftUI

/// Lets somebody allow Siri before they first ask it for music, which is often in the car. Once answered, the choice is changed in the Settings app.
struct DulcetSiriRow: View {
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
