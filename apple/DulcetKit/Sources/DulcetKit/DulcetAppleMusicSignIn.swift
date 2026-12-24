import Foundation
import StoreKit

enum DulcetAppleMusicAnswer: Sendable {
    case token(String)
    /// The person said no.
    case declined
    /// This device can't; the service's own page can.
    case unavailable
}

/// The device's own sign-in to Apple Music: the system asks once, and nothing is typed.
@MainActor
enum DulcetAppleMusicSignIn {
    static func token(for developerToken: String) async -> DulcetAppleMusicAnswer {
#if os(iOS)
        guard await SKCloudServiceController.requestAuthorization() == .authorized else { return .declined }
        do {
            let token = try await SKCloudServiceController().requestUserToken(forDeveloperToken: developerToken)
            return token.isEmpty ? .unavailable : .token(token)
        } catch { return .unavailable }
#else
        return .unavailable
#endif
    }
}
