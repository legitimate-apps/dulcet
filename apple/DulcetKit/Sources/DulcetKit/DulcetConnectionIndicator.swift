import SwiftUI
#if os(iOS)
import UIKit
#endif

/// The one message a screen can show for a connection problem (spec §16.14).
public struct DulcetConnectionIndicator: Equatable, Sendable {
    public enum Cause: Equatable, Sendable {
        case deviceOffline
        case serverUnreachable
        case connectionFailed
        /// Signing in to the saved server, with nothing known about it yet.
        case connecting
        /// The server doesn't take this account's sign-in any more. Trying again brings nothing, signing in does.
        case signInRefused
        case deviceRemoved
        /// A guest of the demo has no sign-in to repeat, only a server of their own to go on with.
        case demoEnded
        /// Somebody else's server stands at the saved address, as it can on another network. Never an invitation to sign in there.
        case differentServer
    }

    public let cause: Cause

    public var title: String {
        switch cause {
        case .deviceOffline: DulcetStrings.readerPageOffline
        case .serverUnreachable: DulcetStrings.readerPageServerUnreachable
        case .connectionFailed: DulcetStrings.connectionFailed
        case .connecting: DulcetStrings.connecting
        case .signInRefused: DulcetStrings.readerPageSignInRefused
        case .deviceRemoved: DulcetStrings.readerPageDeviceRemoved
        case .demoEnded: DulcetStrings.demoOver
        case .differentServer: DulcetStrings.readerPageDifferentServer
        }
    }

    public var symbol: String {
        switch cause {
        case .deviceOffline: "wifi.slash"
        case .serverUnreachable, .connectionFailed, .signInRefused, .deviceRemoved, .demoEnded, .differentServer: "exclamationmark.circle"
        case .connecting: "arrow.triangle.2.circlepath"
        }
    }
    public var offersRetry: Bool { cause != .deviceOffline && cause != .connecting }
    var isRefused: Bool { cause == .signInRefused || cause == .deviceRemoved || cause == .demoEnded }
    /// Trying again brings nothing; the account page says what does.
    var opensAccount: Bool { isRefused || cause == .differentServer }
    var actionTitle: String {
        cause == .demoEnded ? DulcetStrings.demoEnd : isRefused ? DulcetStrings.signInAgain : cause == .differentServer ? DulcetStrings.learnMore : DulcetStrings.tryAgain
    }

    /// The path monitor has its own grace. Wait for unanswered requests too, so a
    /// handoff or a delayed response that clears the failure does not flash a message. An
    /// ordinary sign-in ends before its line is due; one on a dead connection can take a minute,
    /// with every song that is not on the device already dimmed.
    var presentationDelay: Duration {
        switch cause {
        case .serverUnreachable: .seconds(3)
        case .connecting: .seconds(5)
        case .deviceOffline, .connectionFailed, .signInRefused, .deviceRemoved, .demoEnded, .differentServer: .zero
        }
    }

    /// A read can fail while the broader session is still connected. Its fallback is
    /// evidence about the server, while only the platform can establish no network path.
    public static func choose(
        mode: DulcetLibraryReaderMode,
        deviceOffline: Bool,
        connectionFailure: DulcetReaderErrorKind?,
        connecting: Bool,
        serverReadFailed: Bool = false
    ) -> DulcetConnectionIndicator? {
        guard mode != .none else { return nil }
        if connectionFailure == .serverIdentityChanged { return .init(cause: .differentServer) }
        if deviceOffline { return .init(cause: .deviceOffline) }
        if let connectionFailure {
            return .init(cause: connectionFailure.isTransportFailure ? .serverUnreachable : .connectionFailed)
        }
        if connecting { return mode == .deviceOnly ? .init(cause: .connecting) : nil }
        if mode == .deviceOnly || serverReadFailed { return .init(cause: .serverUnreachable) }
        return nil
    }
}

extension DulcetReaderErrorKind {
    var isTransportFailure: Bool { self == .unreachable || self == .timeout }
    /// The server didn't take the sign-in. The pages, and search and Radio, have their own word for it.
    var isRefusedSignIn: Bool { self == .invalidCredentials || self == .authentication }
}

extension DulcetReaderFreshness {
    var isRefusedSignIn: Bool {
        switch self {
        case let .cached(.failed(kind), _), let .unavailable(.failed(kind)): kind.isRefusedSignIn
        default: false
        }
    }
}

extension DulcetReaderUnavailableReason {
    var isConnectionFailure: Bool {
        switch self {
        case .notCachedOffline: true
        case let .failed(kind): kind.isTransportFailure
        default: false
        }
    }
}

extension DulcetReaderFreshness {
    var isConnectionFailure: Bool {
        switch self {
        case .cached(.offline, _): true
        case let .cached(.failed(kind), _): kind.isTransportFailure
        case let .unavailable(reason): reason.isConnectionFailure
        default: false
        }
    }
}

extension DulcetReaderSearchScope {
    var isConnectionFailure: Bool {
        switch self {
        case .deviceOffline: true
        case let .deviceServerFailed(kind, _): kind.isTransportFailure
        default: false
        }
    }
}

#if os(iOS)
/// Says once, for a few seconds, that the server is away, on every page of iPhone and iPad
/// (spec §16.14). Afterwards pale songs say it, until someone asks for the server again.
@MainActor @Observable
final class DulcetConnectionNotice {
    private(set) var isShown = false
    /// Pages on screen with nothing to show. They say it themselves, with Try Again.
    var emptyPages = 0
    /// A pale song was tapped, and what the page says itself may stand far below it.
    private var answersSong = false
    var isVisible: Bool { isShown && (emptyPages == 0 || answersSong) }
    @ObservationIgnored private var current: DulcetConnectionIndicator?
    @ObservationIgnored private var said: DulcetConnectionIndicator?
    @ObservationIgnored private var leaving: Task<Void, Never>?
    @ObservationIgnored private var forgetting: Task<Void, Never>?

    /// What the page on screen knows. An attempt to reconnect clears the cause for a moment: the
    /// same one right after it is not news.
    func report(_ indicator: DulcetConnectionIndicator?) {
        current = indicator
        forgetting?.cancel()
        guard let indicator else {
            isShown = false
            forgetting = Task { [weak self] in
                guard (try? await Task.sleep(for: .seconds(10))) != nil else { return }
                self?.said = nil
            }
            return
        }
        guard indicator != said else { return }
        said = indicator
        say()
    }

    /// Someone asked for something only the server has: a song that is not here, or a fresh page.
    /// False when nothing is wrong.
    @discardableResult func say(toSong: Bool = false) -> Bool {
        guard let current else { return false }
        let before = isVisible
        answersSong = toSong
        isShown = true
        if !before, isVisible { AccessibilityNotification.Announcement(current.title).post() }
        leaving?.cancel()
        // With VoiceOver on, long enough to be read out and to reach Try Again.
        leaving = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(UIAccessibility.isVoiceOverRunning ? 20 : 5))) != nil else { return }
            self?.isShown = false
        }
        return true
    }
}
#endif

extension View {
    /// Pull to refresh. It asks for the server, so a server that is away is said again.
    @ViewBuilder func dulcetRefreshable(_ store: DulcetPresentationStore, _ action: @escaping @MainActor () async -> Void) -> some View {
#if os(iOS)
        refreshable {
            store.connectionNotice.say()
            await action()
        }
#elseif os(macOS)
        refreshable { await action() }
#else
        self
#endif
    }
}
