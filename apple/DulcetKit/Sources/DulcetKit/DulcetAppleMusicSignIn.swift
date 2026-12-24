import Foundation
import StoreKit

/// The device's own sign-in to Apple Music: the system asks once, and nothing is typed.
@MainActor
enum DulcetAppleMusicSignIn {
    /// Nil when this device can't or the person said no to it; the service's own page signs in then,
    /// which needs nothing from the music library here.
    static func token(for developerToken: String) async -> String? {
#if os(iOS)
        guard await SKCloudServiceController.requestAuthorization() == .authorized,
              let token = try? await SKCloudServiceController().requestUserToken(forDeveloperToken: developerToken), !token.isEmpty else { return nil }
        return token
#else
        return nil
#endif
    }
}
