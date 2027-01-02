import CoreGraphics
import Foundation
import Observation
#if os(iOS)
import UIKit
#endif

/// Which credential-store operation a ``DulcetAccountFailureKind/credentialPersistenceFailed``
/// failure came from. The kind and its state are the same either way; the copy is not, because a
/// save fails just after the server accepted the account, while a load fails at launch, when nothing
/// was accepted and the person is told about an account saved earlier.
public enum DulcetCredentialPersistenceOperation: Sendable, Hashable {
    case save
    case load
}

/// The name a connected server goes by on screen: its product's own spelling ("Navidrome", not
/// the ping's lowercase `navidrome`), or the host when the server names no product.
public enum DulcetServerDisplayName {
    private static let products: [String: String] = [
        "navidrome": "Navidrome", "dulcet": "Dulcet Server", "dulcet server": "Dulcet Server",
        "gonic": "gonic", "airsonic": "Airsonic", "airsonic-advanced": "Airsonic-Advanced",
        "subsonic": "Subsonic", "ampache": "Ampache", "lms": "LMS", "jellyfin": "Jellyfin",
        "funkwhale": "Funkwhale", "supysonic": "Supysonic", "nextcloud music": "Nextcloud Music",
    ]

    public static func name(serverType: String, serverURL: String) -> String {
        let type = serverType.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !type.isEmpty else {
            return URLComponents(string: serverURL)?.host.flatMap { $0.isEmpty ? nil : $0 } ?? serverURL
        }
        if let product = products[type.lowercased()] { return product }
        // An unknown product spelled all in lowercase reads as an identifier; capitalise it.
        return type == type.lowercased() ? type.prefix(1).uppercased() + type.dropFirst() : type
    }
}

/// A saved server's row in Account. The connected server goes by the product name its card shows
/// ("Navidrome"), with who and where under it; a server not connected now has no product name
/// known on this device, so it goes by its address.
struct DulcetSavedServerRowText: Equatable {
    let title: String
    let subtitle: String
}

extension DulcetSavedServerRowText {
    init(_ server: DulcetSavedServer, connectedName: String?) {
        let address = DulcetServerAddressDisplay.text(server.serverURL)
        if server.isActive, let name = connectedName?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty,
           name != address {
            title = name
            subtitle = server.username.isEmpty ? address : "\(server.username) · \(address)"
        } else {
            title = address
            subtitle = server.username
        }
    }
}

extension DulcetSavedServerRowText {
    /// The subtitle's parts, who then where, for a layout that gives each its own line.
    var subtitleLines: [String] {
        subtitle.components(separatedBy: " · ").filter { !$0.isEmpty }
    }
}

/// A saved server's row as Apple TV's Account page lists it. The selection mark means "this is
/// the server you are using now", so only a live session draws it: signed out, or with the saved
/// account not reconnected, every saved server is listed without one. The row goes by the
/// server's name whenever the page knows it, connected or saved.
struct DulcetSavedServerRow: Equatable {
    let text: DulcetSavedServerRowText
    let isSelected: Bool
}

extension DulcetSavedServerRow {
    init(_ server: DulcetSavedServer, connection: DulcetAccountConnectionStatus) {
        switch connection {
        case let .connected(account):
            text = DulcetSavedServerRowText(server, connectedName: account.serverName)
            isSelected = server.isActive
        case let .saved(serverName):
            text = DulcetSavedServerRowText(server, connectedName: serverName)
            isSelected = false
        case .idle, .connecting, .failed:
            text = DulcetSavedServerRowText(server, connectedName: nil)
            isSelected = false
        }
    }
}

/// Whether the Connections page may add or upgrade to the HTTPS address typed into it: only an
/// `https://` address, and not while an enrollment is already running. Enrollment works from the
/// saved credentials, so a saved account that is not connected may still add one.
enum DulcetConnectionsEnrollmentInput {
    static func canSubmit(address: String, enrolling: Bool) -> Bool {
        !enrolling && address.lowercased().hasPrefix("https://")
    }
}

public struct DulcetAccountErrorContext: Sendable, Hashable {
    public let kind: DulcetAccountFailureKind
    public let serverName: String
    public let targetHost: String?
    public let invalidServerURLIsInternationalized: Bool
    public let persistenceOperation: DulcetCredentialPersistenceOperation
    /// This device was let in with a key of its own, so nobody typed a password that could be wrong.
    public let hasOwnKey: Bool

    public init(
        kind: DulcetAccountFailureKind,
        serverName: String,
        targetHost: String? = nil,
        invalidServerURLIsInternationalized: Bool = false,
        persistenceOperation: DulcetCredentialPersistenceOperation = .save,
        hasOwnKey: Bool = false
    ) {
        self.hasOwnKey = hasOwnKey
        self.kind = kind
        self.serverName = serverName
        self.targetHost = targetHost
        self.invalidServerURLIsInternationalized = invalidServerURLIsInternationalized
        self.persistenceOperation = persistenceOperation
    }
}

/// The exhaustive switch is intentional: a new presentation kind cannot compile without copy.
public enum DulcetAccountErrorPresenter {
    public static func presentation(
        for context: DulcetAccountErrorContext
    ) -> DulcetAccountFailurePresentation {
        let copy: (title: String, message: String, recovery: String) = switch context.kind {
        case .invalidServerURL where context.invalidServerURLIsInternationalized:
            (
                "Write the Address Without Special Letters",
                "Dulcet can’t open an address with letters such as ü in it.",
                "Enter it as punycode, such as xn--msik-0ra.example.com for müsik.example.com."
            )
        case .invalidServerURL:
            (
                "Check the Server Address",
                "This doesn’t look like a server address.",
                "Enter all of it, such as https://music.example.com."
            )
        case .transportUnreachable:
            (
                "Can’t Reach the Server",
                "Nothing answered at this address.",
                "Check the address and your network, and that the server is turned on."
            )
        case .localNetworkAccessDenied:
            (
                "Allow Dulcet to Find Devices on Your Local Network",
                "Your server is on your local network, and Dulcet isn’t allowed to reach it yet.",
                "Turn on Local Network for Dulcet in Settings. Dulcet connects as soon as it’s on."
            )
        case .transportTimeout:
            (
                "The Server Took Too Long to Respond",
                "It may be busy, or the connection slow.",
                "Try again in a moment."
            )
        case .transportCancelled:
            (
                "Connection Canceled",
                "Dulcet stopped connecting.",
                "Try again whenever you like."
            )
        case .tlsUntrusted:
            (
                "This Server’s Certificate Isn’t Trusted",
                "Dulcet stopped before sending your password.",
                "Renew the certificate. If you made it yourself, install its CA certificate on this device."
            )
        case .localNetworkPolicyRejected:
            (
                "This Address Isn’t Encrypted",
                "Others on the network could read your password.",
                "At home, turn on Allow HTTP on this local network. Elsewhere, use an https address."
            )
        case .redirectRejected:
            (
                "The Server Sent Dulcet to Another Address",
                "That address isn’t safe to sign in at.",
                "Enter the server’s own https address."
            )
        case .serverIdentityChanged:
            (
                "A Different Server Answered",
                "This address leads to another server now, so Dulcet didn’t sign in.",
                "On another network, go back to yours. If you changed servers, type your password again to connect to the new one."
            )
        case .malformedEnvelope:
            (
                "Dulcet Couldn’t Read the Server’s Answer",
                "Something answered at this address, but not the way a music server does.",
                "Check the address. If it’s right, update the server."
            )
        case .incompatibleProtocol:
            (
                "This Server Is Too Old for Dulcet",
                "Its version doesn’t work with this app.",
                "Update the server, then try again."
            )
        case .notASubsonicServer:
            (
                "This Isn’t a Music Server Dulcet Knows",
                "Something answered at this address, but not a Dulcet or Subsonic server.",
                "Check the address and the number after the colon."
            )
        case .responseTooLarge:
            (
                "The Server’s Answer Was Too Large",
                "It sent more than Dulcet can read at once.",
                "Try again. If it keeps happening, update the server."
            )
        case .knownServerError:
            (
                "The Server Couldn’t Sign You In",
                "It answered with an error of its own.",
                "Try again in a moment. If it keeps happening, check the server."
            )
        case .unknownServerError:
            (
                "Something Is Wrong on the Server",
                "It answered with an error Dulcet doesn’t know.",
                "Try again in a moment. If it keeps happening, check the server."
            )
        case .deviceRemoved:
            (
                "This Device Was Removed",
                "It was removed from the devices of your account.",
                "To use your server here again, let it in from another device or enter your password. Music downloaded here still plays."
            )
        case .invalidCredentials where context.hasOwnKey:
            (
                "This Device Has to Sign In Again",
                "Your server no longer accepts the sign-in it was given.",
                "Let it in again from another device, or enter your password."
            )
        case .invalidCredentials:
            (
                "Wrong Username or Password",
                "The server didn’t accept them.",
                "Check both, then try again."
            )
        case .tokenAuthenticationUnsupported:
            (
                "Dulcet Can’t Sign In to This Account",
                "The server wants its password sent in a way Dulcet doesn’t support.",
                "Turn on token authentication on the server, or use another account."
            )
        case .forbidden:
            (
                "This Account Isn’t Allowed to Connect",
                "The server knows the account, but turned it away.",
                "Ask whoever runs the server to allow apps for this account."
            )
        case .unsupportedAuthenticationChallenge:
            (
                "Another Sign-In Is in the Way",
                "Something in front of the server asks for a sign-in of its own, which Dulcet can’t give.",
                "Ask whoever runs the server for an address without it."
            )
        case .crossOriginRedirectRejected:
            (
                "Sign-In Goes Through Another Site",
                context.targetHost.map {
                    "The server sends you to \($0) first."
                } ?? "The server sends you to another site first.",
                "Enter an address that leads straight to the music server, or let /rest/ through without that site’s SSO."
            )
        case .capabilityUnsupported:
            (
                "This Server Is Too Old for Dulcet",
                "It lacks something Dulcet needs to sign in.",
                "Update the server, then try again."
            )
        case .credentialPersistenceFailed where context.persistenceOperation == .load:
            (
                "Your Saved Account Could Not Be Opened",
                "Dulcet found your account on this device, but not its password.",
                "Sign in again to save it here."
            )
        case .credentialPersistenceFailed:
            (
                "The Account Could Not Be Saved",
                "The server let you in, but this device didn’t save your password.",
                "Try again. If you’re asked about the Keychain, allow it."
            )
        case .localPersistenceFailed:
            (
                "The Local Library Could Not Be Updated",
                "The server let you in, but Dulcet couldn’t update the music list on this device.",
                "Quit and reopen Dulcet, then try again. If it keeps happening, update Dulcet."
            )
        case .unrecognizedFailure:
            (
                "Signing In Didn’t Work",
                "Something went wrong that Dulcet doesn’t recognize.",
                "Try again. If it keeps happening, update Dulcet."
            )
        }

        let localizationPrefix = if context.kind == .invalidServerURL &&
            context.invalidServerURLIsInternationalized {
            "account.error.unsupportedInternationalizedHost"
        } else if context.kind == .credentialPersistenceFailed &&
            context.persistenceOperation == .load {
            "account.error.credentialPersistenceFailed.load"
        } else if context.kind == .invalidCredentials && context.hasOwnKey {
            "account.error.keyEnded"
        } else {
            "account.error.\(context.kind.rawValue)"
        }
        let localizedMessage: String
        if context.kind == .crossOriginRedirectRejected {
            localizedMessage = DulcetStrings.dynamicFormatted(
                "\(localizationPrefix).message",
                fallback: "The server sends you to %@ first.",
                context.targetHost ?? "another host"
            )
        } else {
            localizedMessage = DulcetStrings.dynamicText(
                "\(localizationPrefix).message",
                fallback: copy.message
            )
        }
        return DulcetAccountFailurePresentation(
            kind: context.kind,
            serverName: context.serverName,
            title: DulcetStrings.dynamicText(
                "\(localizationPrefix).title",
                fallback: copy.title
            ),
            message: localizedMessage,
            recovery: DulcetStrings.dynamicText(
                "\(localizationPrefix).recovery",
                fallback: copy.recovery
            ),
            targetHost: context.targetHost
        )
    }
}

@MainActor
public protocol DulcetAccountConnectOperation: AnyObject {
    func cancel()
}

@MainActor
public protocol DulcetAccountConnecting: AnyObject {
    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation

    /// With what is saved, not typed: an address without encryption first says that it is still the server of `savedIdentity`.
    func connectAgain(
        _ request: DulcetAccountConnectRequest,
        savedIdentity: String,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation
}

extension DulcetAccountConnecting {
    public func connectAgain(
        _ request: DulcetAccountConnectRequest,
        savedIdentity: String,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation { connect(request, completion: completion) }
}

public struct DulcetLibraryBrowseRequest: Sendable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let providerInstanceID: String
    public let normalizedServerURL: String
    public let username: String
    public let password: String
    public let allowLocalHTTP: Bool

    public init(
        providerInstanceID: String,
        normalizedServerURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool
    ) {
        self.providerInstanceID = providerInstanceID
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
    }

    public var description: String { "DulcetLibraryBrowseRequest(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("libraryBrowseRequest", "<redacted>" as Any)], displayStyle: .struct)
    }
}

public enum DulcetLibraryBrowseOutcome: Sendable {
    /// A fast, incomplete first paint. Albums carry no track lists, and the SAME operation will
    /// deliver again. A preview is deliberately not a `.loaded`: everything a caller does once a
    /// library open has finished — releasing the operation, starting the refresh cadence — is
    /// wrong to do while the authoritative read is still in flight.
    case preview(
        musicFolders: [DulcetMusicFolder],
        artists: [DulcetArtist],
        albums: [DulcetAlbum]
    )
    /// The authoritative result of this open. Nothing further is delivered for it.
    case loaded(
        musicFolders: [DulcetMusicFolder],
        artists: [DulcetArtist],
        albums: [DulcetAlbum]
    )
    case failed(DulcetLibraryFailure)
    case cancelled
}

@MainActor
public protocol DulcetLibraryBrowseOperation: AnyObject {
    func cancel()
}

@MainActor
public protocol DulcetLibraryBrowsing: AnyObject {
    func browse(
        _ request: DulcetLibraryBrowseRequest,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation
}

public enum DulcetAlbumTracksOutcome: Sendable {
    case loaded([DulcetTrack])
    case failed(DulcetLibraryFailure)
    case cancelled
}

/// Reading one album's track list. Separate from `DulcetLibraryBrowsing` because a browser that
/// serves a committed local snapshot already has every track and never needs it.
@MainActor
public protocol DulcetAlbumTracksLoading: AnyObject {
    func loadAlbumTracks(
        _ request: DulcetLibraryBrowseRequest,
        albumRawID: String,
        completion: @escaping @MainActor (DulcetAlbumTracksOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation
}

@MainActor
public protocol DulcetCommittedLibraryBrowsing: AnyObject {
    func browseCommitted(
        providerInstanceID: String,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation
}

@MainActor
public protocol DulcetLibraryRefreshOperation: AnyObject {
    func cancel()
}

@MainActor
public protocol DulcetLibraryRefreshScheduling: AnyObject {
    func schedule(
        after delay: Duration,
        action: @escaping @MainActor () -> Void
    ) -> any DulcetLibraryRefreshOperation
}

@MainActor
public final class DulcetMonotonicLibraryRefreshScheduler: DulcetLibraryRefreshScheduling {
    public init() {}

    public func schedule(
        after delay: Duration,
        action: @escaping @MainActor () -> Void
    ) -> any DulcetLibraryRefreshOperation {
        DulcetTaskLibraryRefreshOperation(delay: delay, action: action)
    }
}

@MainActor
private final class DulcetTaskLibraryRefreshOperation: DulcetLibraryRefreshOperation {
    private var task: Task<Void, Never>?

    init(delay: Duration, action: @escaping @MainActor () -> Void) {
        task = Task {
            do {
                try await ContinuousClock().sleep(for: delay)
                guard !Task.isCancelled else { return }
                action()
            } catch {
                // Cancellation is the only expected failure for the monotonic cadence sleep.
            }
        }
    }

    func cancel() {
        task?.cancel()
        task = nil
    }
}

public struct DulcetSearchPageRequest: Sendable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let providerInstanceID: String
    public let normalizedServerURL: String
    public let username: String
    public let password: String
    public let allowLocalHTTP: Bool
    public let query: String
    public let artistCount: Int
    public let artistOffset: Int
    public let albumCount: Int
    public let albumOffset: Int
    public let trackCount: Int
    public let trackOffset: Int

    public init(
        providerInstanceID: String,
        normalizedServerURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool,
        query: String,
        artistCount: Int,
        artistOffset: Int,
        albumCount: Int,
        albumOffset: Int,
        trackCount: Int,
        trackOffset: Int
    ) {
        self.providerInstanceID = providerInstanceID
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
        self.query = query
        self.artistCount = artistCount
        self.artistOffset = artistOffset
        self.albumCount = albumCount
        self.albumOffset = albumOffset
        self.trackCount = trackCount
        self.trackOffset = trackOffset
    }

    public var description: String { "DulcetSearchPageRequest(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("searchPageRequest", "<redacted>" as Any)], displayStyle: .struct)
    }
}

public struct DulcetSearchPage: Sendable, Hashable {
    public let results: [DulcetSearchResult]
    public let artistResultCount: Int
    public let albumResultCount: Int
    public let trackResultCount: Int
    /// Raw server rows, before deduplication. Advance each cursor in the same units as hasMore.
    public let artistConsumedRowCount: Int
    public let albumConsumedRowCount: Int
    public let trackConsumedRowCount: Int
    public let artistHasMore: Bool
    public let albumHasMore: Bool
    public let trackHasMore: Bool

    public init(
        results: [DulcetSearchResult],
        artistResultCount: Int,
        albumResultCount: Int,
        trackResultCount: Int,
        artistConsumedRowCount: Int,
        albumConsumedRowCount: Int,
        trackConsumedRowCount: Int,
        artistHasMore: Bool,
        albumHasMore: Bool,
        trackHasMore: Bool
    ) {
        self.results = results
        self.artistResultCount = artistResultCount
        self.albumResultCount = albumResultCount
        self.trackResultCount = trackResultCount
        self.artistConsumedRowCount = artistConsumedRowCount
        self.albumConsumedRowCount = albumConsumedRowCount
        self.trackConsumedRowCount = trackConsumedRowCount
        self.artistHasMore = artistHasMore
        self.albumHasMore = albumHasMore
        self.trackHasMore = trackHasMore
    }
}

/// One core search page's per-kind counts, named and typed exactly as the exported core page DTO
/// declares them.
///
/// The app target conforms that DTO with an empty extension, so no hand-written line there can
/// cross one kind's count into another's; the only mapping is `DulcetSearchPage.init(results:counts:)`,
/// which the package tests drive directly. The DTO itself has no initializer visible to Swift, so a
/// mapping written against it could not be tested at all.
public protocol DulcetSearchPageCounts {
    var artistResultCount: Int32 { get }
    var albumResultCount: Int32 { get }
    var trackResultCount: Int32 { get }
    var artistConsumedRowCount: Int32 { get }
    var albumConsumedRowCount: Int32 { get }
    var trackConsumedRowCount: Int32 { get }
    var artistHasMore: Bool { get }
    var albumHasMore: Bool { get }
    var trackHasMore: Bool { get }
}

extension DulcetSearchPage {
    public init(results: [DulcetSearchResult], counts: some DulcetSearchPageCounts) {
        self.init(
            results: results,
            artistResultCount: Int(counts.artistResultCount),
            albumResultCount: Int(counts.albumResultCount),
            trackResultCount: Int(counts.trackResultCount),
            artistConsumedRowCount: Int(counts.artistConsumedRowCount),
            albumConsumedRowCount: Int(counts.albumConsumedRowCount),
            trackConsumedRowCount: Int(counts.trackConsumedRowCount),
            artistHasMore: counts.artistHasMore,
            albumHasMore: counts.albumHasMore,
            trackHasMore: counts.trackHasMore
        )
    }
}

public enum DulcetSearchPageOutcome: Sendable {
    case loaded(DulcetSearchPage)
    case failed(DulcetSearchFailure)
    case cancelled
}

private enum DulcetLibrarySelection {
    case album(DulcetProviderItemID)
    case artist(DulcetProviderItemID)
}

@MainActor
public protocol DulcetSearchOperation: AnyObject {
    func cancel()
}

@MainActor
public protocol DulcetServerSearching: AnyObject {
    func search(
        _ request: DulcetSearchPageRequest,
        completion: @escaping @MainActor (DulcetSearchPageOutcome) -> Void
    ) -> any DulcetSearchOperation
}

/// Live presentation source for account setup. Network and persistence adapters stay replaceable.
public struct DulcetSavedServer: Identifiable, Sendable, Hashable {
    public let id: String
    public let serverURL: String
    public let username: String
    public let isActive: Bool
}

/// Decisions are supplied by the shared Kotlin core in production.
@MainActor
public struct DulcetAccountIdentityPolicy {
    public let samePrincipal: (String, String, String, String) -> Bool
    public let isReplacement: (String, String) -> Bool
    /// What a saved account, whose server is the one with this identity, is to one that another device handed over.
    public let joinedAddress: (DulcetAccountConnectRequest, String, DulcetAccountConnectRequest) -> DulcetJoinedAddress
    public init(samePrincipal: @escaping (String, String, String, String) -> Bool,
                isReplacement: @escaping (String, String) -> Bool,
                joinedAddress: @escaping (DulcetAccountConnectRequest, String, DulcetAccountConnectRequest) -> DulcetJoinedAddress = { _, _, _ in .another }) {
        self.samePrincipal = samePrincipal
        self.isReplacement = isReplacement
        self.joinedAddress = joinedAddress
    }
    public static let exact = Self(samePrincipal: { $0 == $2 && $1 == $3 },
                                  isReplacement: { !$0.isEmpty && !$1.isEmpty && $0 != $1 })
}

/// Somebody or something else, the very same, or the same under another address. The names are the core's.
public enum DulcetJoinedAddress: String, Sendable { case another = "Another", same = "Same", saved = "Saved", savedIsPlain = "SavedIsPlain" }

/// Where an account goes that another device handed over.
public struct DulcetJoinedAccount: Equatable, Sendable {
    /// What to sign in with here.
    public let request: DulcetAccountConnectRequest
    /// The same account at the address that came over. A key from there can be ended there for sure.
    public let joined: DulcetAccountConnectRequest
    /// It stands beside what is saved here, and takes nobody's place.
    public let isAnother: Bool
    public let savedID: String?
    /// What this person has here belongs to that plain address of the same server, and can't come along.
    public let staysAt: String?

    init(_ joined: DulcetAccountConnectRequest, request: DulcetAccountConnectRequest? = nil, savedID: String? = nil, isAnother: Bool = false, staysAt: String? = nil) {
        self.request = request ?? joined; self.joined = joined; self.savedID = savedID
        self.isAnother = isAnother; self.staysAt = staysAt
    }
}

/// Whether the server at a saved address, answering with another identity, still holds the library
/// this device knows.
public enum DulcetLibraryCheckOutcome: Sendable {
    /// It does, and the new identity is accepted: nothing here changes for the person.
    case sameLibrary
    case otherLibrary
    /// The server did not say; nothing was decided or changed.
    case failed(DulcetAccountFailurePresentation)
}

/// Saved account, its saved identity, the identity that just answered, and the request it answered.
public typealias DulcetLibraryCheck = @MainActor (String, String, String, DulcetAccountConnectRequest,
    @escaping @MainActor (DulcetLibraryCheckOutcome) -> Void) -> any DulcetAccountConnectOperation

@MainActor
public protocol DulcetSavedServerManaging: AnyObject {
    var savedServers: [DulcetSavedServer] { get }
    /// The server won't have the sign-in of the account in use here. What is kept of it can still be given up.
    var offersSignOutWhileRefused: Bool { get }
    /// Whether the active saved account can be signed out (connected, offline or refused).
    var canSignOut: Bool { get }
    func canTrySavedSignIn(_ form: DulcetAccountConnectRequest) -> Bool
    var pendingDownloadRemovalCount: Int? { get }
    /// Unsent changes of the account a sign-in or server replacement would remove, when any exist or could not be counted.
    var pendingReplacementChanges: DulcetSignOutOffer? { get }
    /// Counts unsent changes for the active account directly from storage when no reader is open.
    func pendingAccountChangeCount() -> Int64?
    var signOutAccountID: String? { get }
    func signOut(discarding count: Int64?, askAgain: @escaping @MainActor (Int64?) -> Void)
    func leaveDemo(opening form: DulcetAccountConnectRequest?)
    func retryFailedReplacement() -> Bool
    /// How many downloads of the account in use would leave with it, as far as it can be read.
    var downloadsOfAccount: Int { get }
    /// The saved server a timer retry is reconnecting to, while that retry runs, or nil.
    var quietReconnectServerName: String? { get }
    func addServer()
    /// The account page went away.
    func accountPageClosed()
    /// Asks for the account that is open here instead of the form that was begun beside it. False: there is none.
    func reconnectOpenAccount() -> Bool
    /// Whoever signs in again gets back into what they have here, also when the other device knows their server by another address. Unless
    /// the saved address is no good any more: then they come in by the one that just worked, beside what is here.
    func besideSaved(_ joined: DulcetAccountConnectRequest) async -> DulcetJoinedAccount
    /// Starts a fresh form and remembers where to end a device key if it isn't kept.
    func willTry(_ account: DulcetJoinedAccount)
    func selectSavedServer(_ id: String)
    func confirmServerReplacement()
    func sendChangesThenConfirmReplacement()
    func cancelServerReplacement()
    /// The home address that answers only without encryption, while somebody is being asked whether to go on.
    var plainHTTPOffer: String? { get }
    func answerPlainHTTPOffer(connect: Bool)
}

public extension DulcetSavedServerManaging {
    var pendingReplacementChanges: DulcetSignOutOffer? { nil }
    func pendingAccountChangeCount() -> Int64? { 0 }
    func sendChangesThenConfirmReplacement() {}
}

@MainActor
public final class DulcetAccountDataSource: DulcetDataSource, DulcetExternalPlaybackPreparing, DulcetSavedServerManaging {
    private let connector: any DulcetAccountConnecting
    private let credentialStore: (any DulcetCredentialStoring)?
    private let libraryBrowser: (any DulcetLibraryBrowsing)?
    private let artworkFetcher: (any DulcetArtworkFetching)?
    private let artworkMemoryCache = DulcetArtworkMemoryCache()
    private let coverLoadCoalescer = DulcetArtworkFetchCoalescer<CoverLoadKey, DulcetArtworkFetchOutcome>()
    private struct CoverLoadKey: Hashable {
        let generation: Int
        let serverID: String
        let artworkKey: String
        let sizeBucket: DulcetArtworkSizeBucket
        let cachedOnly: Bool
        let excludedSizeBuckets: Set<DulcetArtworkSizeBucket>
    }
    @MainActor
    private final class CoverLoadState {
        var cancelled = false
        var fetchOperation: (any DulcetArtworkFetchOperation)?
        var decodeTask: Task<Void, Never>?
        func cancel() {
            guard !cancelled else { return }
            cancelled = true
            fetchOperation?.cancel()
            fetchOperation = nil
            decodeTask?.cancel()
            decodeTask = nil
        }
    }
    private var ownerArtworkKeys: [DulcetArtworkOwner: String] = [:]
    /// The cover made for each album without one, by album id, and whether a better one could still
    /// be made (the artist's photo or the album's own words were out of reach).
    private var madeCovers: [String: (key: String, settled: Bool)] = [:]
    /// In the order they were asked for; the first few are running.
    private var madeCoverJobs: [DulcetMadeCoverJob] = []
    private var madeCoversRunning = 0
    /// The album whose made cover is shown for want of a real picture under this key.
    private var albumsShowingMadeCover: [String: String] = [:]
    /// When the server was last asked again about a cover it answered with its stock image.
    private var standInChecks: [DulcetArtworkCacheKey: ContinuousClock.Instant] = [:]
    /// Albums the server is being asked about, or has given a definite answer for.
    private var albumsAskedForOwnCover: Set<String> = []
    private var artworkReplacedHandler: (@MainActor () -> Void)?
    /// The Lock Screen's copy of a replaced picture is the player's to refresh.
    public var onArtworkReplaced: (@MainActor (DulcetArtworkChange) -> Void)?
    var onQueueRemoved: (@MainActor (String) -> Void)?
    var removingActiveAccount: Bool {
        accountRemovalStatus == .removing && (questionedServerID == nil || questionedServerID == providerInstanceID)
    }
    /// The account is about to leave this device; its credentials are still there.
    public var onAccountEnding: (@MainActor () -> Void)?
    private var artworkGeneration = 0
    private var installingAuthenticatedAccount = false
    private var rejectedArtworkServerIDs: Set<String> = []
    private var handlingIdentityRejection = false
    private let serverSearch: (any DulcetServerSearching)?
    private let playbackController: (any DulcetPlaybackControlling)?
    private let downloadController: (any DulcetDownloadControlling)?
    private let accountRemovalTimeout: Duration
    private let searchDebounce: Duration
    private let libraryRefreshCadence: Duration
    private let libraryRefreshScheduler: any DulcetLibraryRefreshScheduling
    private let acceptServerIdentity: @MainActor (String, String) -> Bool
    private let readServerIdentity: @MainActor (String) -> String?
    private let seedServerIdentity: @MainActor (String, String) -> Bool
    private let readSavedPrincipal: @MainActor (String) -> (serverURL: String, username: String)?
    private let checkLibrary: DulcetLibraryCheck?
    private let libraryQuestionAnswered: @MainActor (String) -> Void
    private let identityPolicy: DulcetAccountIdentityPolicy
    private let countAccountDownloads: (@MainActor (String) -> Int?)?
    private let countAccountPendingChanges: (@MainActor (String) -> Int64?)?
    private let removeSavedAccountData: (@MainActor (String, @MainActor () -> Int64) async -> Bool)?
    private let prepareSavedServerRoutes: (@MainActor (String) -> Void)?
    private var addingServer = false
    /// The account whose music is open here, while the account page shows another sign-in, or a changed one, in its place.
    private struct AccountBehindForm {
        var form: DulcetAccountConnectRequest
        var status: DulcetAccountConnectionStatus
        var passwordFrom: String?
        let reconnects: Bool
        let place: DulcetSidebarDestination
        /// The page went away while its form was being signed in with.
        var pageIsClosed = false
    }
    private var accountBehindForm: AccountBehindForm?
    var hasAccountBehindForm: Bool { accountBehindForm != nil }
    /// What covers and downloads go by, whatever is being typed on the account page.
    private var openAccount: (form: DulcetAccountConnectRequest, status: DulcetAccountConnectionStatus) {
        accountBehindForm.map { ($0.form, $0.status) } ?? (currentSnapshot.accountForm, currentSnapshot.accountConnection)
    }
    private var switchingToServerID: String?
    /// The sign-in on the account page is the open account's own, as it is saved or changed; not a new server's or another saved one's.
    private var formIsOpenAccounts: Bool { !addingServer && selectedID == providerInstanceID }
    private var pendingConnection: (@MainActor () -> Void)?
    private var stageConnection: (@MainActor () throws -> (@MainActor (Bool) -> Void)?)?
    private var finishStaging: (@MainActor (Bool) -> Void)?
    private var refusalLook: Task<Void, Never>?
    /// The saved account the open question is about.
    private var questionedServerID: String?
    private var preSubmissionSnapshot: DulcetSnapshot?
    private var pendingHTTP: (request: DulcetAccountConnectRequest, passwordFrom: String?, inPlace: Bool)?
    public var plainHTTPOffer: String? { pendingHTTP?.request.serverURL }
    private var replacementGeneration = 0
    private var replacementDownloadCount: Int?
    public var pendingDownloadRemovalCount: Int? { accountRemovalStatus == .idle ? replacementDownloadCount : nil }
    public private(set) var pendingReplacementChanges: DulcetSignOutOffer?
    private var replacementOfferSequence = 0
    private var replacementPendingCountSeen: Int64? = 0
    private var replacementAllowsSending = false
    public var downloadsOfAccount: Int { downloadController?.downloadCountToRemove ?? 0 }
    private let providerInstanceIDFactory: @MainActor () -> String
    /// The library reader for the account, when this app reads its library through one (§16.18).
    /// While it holds an account, Library and Search are drawn from it and nothing here reads
    /// or syncs the library.
    public let librarySession: DulcetLibrarySession?
    /// Tracks already handed to queue restoration from reader screens.
    private var restorationTrackIDs = Set<DulcetProviderItemID>()
    private var snapshotHandler: (@MainActor (DulcetSnapshot) -> Void)?
    private var activeOperation: (any DulcetAccountConnectOperation)?
    private var activeLibraryOperation: (any DulcetLibraryBrowseOperation)?
    private var activeSearchOperation: (any DulcetSearchOperation)?
    private var searchDebounceTask: Task<Void, Never>?
    private var accountRemovalTask: Task<Void, Never>?
    private var accountRemovalWatchdog: Task<Void, Never>?
    private var accountRemovalID: UUID?
    private var committedRemoval: (@MainActor () -> Void)?
    private var removalStep = ""
    private var removalStepStarted = ContinuousClock.now
    /// When this device's own key was last asked about after something was refused.
    private var keyChecked: ContinuousClock.Instant?
    private var libraryRefreshOperation: (any DulcetLibraryRefreshOperation)?
    private let reconnectDelays: any DulcetDelayScheduling
    private var reconnectRetry: (any DulcetLibraryReaderCancellable)?
    private var reconnectRetryDelay: Duration = .seconds(2)
    /// Whether the attempt running is a timer retry of the saved account (§16.14).
    private var reconnectRetryRunsQuietly = false
    private var reconnectForeground = true
    private var reconnectReachable = true
    private var savedReconnectEnabled = false
    private var savedConnectionPending = false
    /// The first sign-in found no server and is tried again by itself, until it connects or is refused.
    private var savedConnectionTriesAgain = false
    /// The last answer allows another try. Cancel, and a refusal, do not.
    private var reconnectWillRepeat = false
    private var generation = 0
    private let localNetworkAccess: (any DulcetLocalNetworkAccessProbing)?
    /// Watching for local-network access to be granted after a connection it blocked.
    private var localNetworkWatch: (any DulcetLocalNetworkAccessWatch)?
    /// Identifies the live watch, so an answer from one that was cancelled is never acted on.
    private var localNetworkWatchID: UUID?
    /// The connection the privacy check refused, while that refusal stands and the watch waits
    /// for a grant to retry it.
    private var localNetworkRefusedRequest: DulcetAccountConnectRequest?
    /// Set when a grant has already retried the connection the person asked for, so a server
    /// that stays unreachable is reported rather than retried again and again.
    private var localNetworkRetryUsed = false
    private var libraryGeneration = 0
    private var searchGeneration = 0
    private var providerInstanceID: String? {
        // Album and cover ids belong to one account, so nothing remembered or under way carries over.
        didSet { if providerInstanceID != oldValue { forgetArtworkOwners() } }
    }
    private var accountRemovalStatus: DulcetAccountRemovalStatus = .idle
    private var savedServerName: String?
    private var searchQuery = ""
    private var searchResults: [DulcetSearchResult] = []
    private var searchConsumedRows: [DulcetSearchResultKind: Int] = [:]
    private var searchHasMoreKinds: Set<DulcetSearchResultKind> = []
    private var searchLoadingMoreKind: DulcetSearchResultKind?
    private var searchFailure: DulcetSearchFailure?
    private var libraryMusicFolders: [DulcetMusicFolder] = []
    private var libraryArtists: [DulcetArtist] = []
    private var libraryAlbums: [DulcetAlbum] = []
    private var downloadStateChangeHandler: (@MainActor () -> Void)?
    /// What the controller last said for each track a row asked about, so drawing a list does not
    /// read the download database once per row per frame. Only changes without a song ID
    /// need a fresh read of all the marks.
    private var downloadMarks: [DulcetProviderItemID: DownloadMark] = [:]
    private var refreshMarksAgain = false
    private var reportedDuringRead = Set<DulcetProviderItemID>()
    private var downloadMarksRead: Task<Void, Never>?

    @MainActor @Observable
    final class DownloadMark {
        fileprivate(set) var state: DulcetDownloadState
        init(_ state: DulcetDownloadState) { self.state = state }
    }
    private var activeAlbumTracksOperation: (any DulcetLibraryBrowseOperation)?
    private var albumTracksGeneration = 0
    /// Play All's reads of the albums whose track lists nobody has read yet.
    private var libraryPlayGeneration = 0
    private var libraryPlayUnread: [DulcetProviderItemID] = []
    private var libraryPlayOutstanding = 0
    private var libraryPlayShuffle = false
    private var libraryPlayActive = false
    private var libraryPlayOperations: [any DulcetLibraryBrowseOperation] = []
    /// How many of Play All's album reads run at once: a few, not the whole library at once.
    private static let libraryPlayConcurrentReads = 4
    private var selectedAlbumTracksFailure: DulcetLibraryFailure?
    /// Whether the library currently held was read to completion for the current connection.
    private var libraryReadCompleted = false
    /// Queue edits the playback controller refused, carried on every snapshot.
    private var refusedQueueEdits = 0
    private var queueEditConfirmation: DulcetQueueEditConfirmation?
    private var queueEditConfirmationSequence = 0

    /// Word that Play Next or Add to Queue took (the brief confirmation the surfaces show).
    private func confirmation(for intent: DulcetQueueEditIntent) -> DulcetQueueEditConfirmation? {
        let (placement, addition): (DulcetQueueEditConfirmation.Placement, DulcetQueueAddition)
        switch intent {
        case let .playNext(value): (placement, addition) = (.playNext, value)
        case let .playLater(value): (placement, addition) = (.addToQueue, value)
        default: return nil
        }
        queueEditConfirmationSequence += 1
        return DulcetQueueEditConfirmation(
            sequence: queueEditConfirmationSequence,
            placement: placement,
            trackCount: addition.tracks.count,
            title: addition.tracks.count == 1 ? addition.tracks.first?.title : nil
        )
    }
    /// What starting playback does to the surface the person is on.
    private let playbackStartNavigation: DulcetPlaybackStartNavigation
    /// The playback controller's latest presentation. Every publication carries it, so the
    /// now-playing state survives navigation instead of being dropped by whichever publication
    /// happened not to pass it along — the persistent mini-player and the macOS Playback menu
    /// both read it from every snapshot, whatever the destination.
    private var latestPlaybackPresentation: DulcetPlaybackPresentation = .unavailable
    private var awaitingProtectedDataRestore = false {
        didSet {
            // A CarPlay list asks again on each change, even while Keychain is still locked.
            if oldValue != awaitingProtectedDataRestore { librarySession?.waitingForFirstUnlock = awaitingProtectedDataRestore }
        }
    }
    public var onProtectedDataAvailable: (@MainActor () -> Void)?
    #if os(iOS)
    nonisolated(unsafe) private var protectedDataObservers: [any NSObjectProtocol] = []
    #endif

    static let defaultSearchDebounce: Duration = .milliseconds(250)
    private static let searchPageSize = 20

    public private(set) var currentSnapshot: DulcetSnapshot
    public var canDownload: Bool { downloadController?.canDownload == true }

    public var downloadsEnabled: Bool {
        downloadController?.downloadsEnabled == true
    }

    public init(
        connector: any DulcetAccountConnecting,
        credentialStore: (any DulcetCredentialStoring)? = nil,
        libraryBrowser: (any DulcetLibraryBrowsing)? = nil,
        artworkFetcher: (any DulcetArtworkFetching)? = nil,
        serverSearch: (any DulcetServerSearching)? = nil,
        playbackController: (any DulcetPlaybackControlling)? = nil,
        downloadController: (any DulcetDownloadControlling)? = nil,
        initialRequest: DulcetAccountConnectRequest = .empty,
        searchDebounce: Duration = .milliseconds(250),
        accountRemovalTimeout: Duration = .seconds(30),
        libraryRefreshCadence: Duration = .seconds(86_400),
        libraryRefreshScheduler: any DulcetLibraryRefreshScheduling =
            DulcetMonotonicLibraryRefreshScheduler(),
        providerInstanceIDFactory: @escaping @MainActor () -> String = { UUID().uuidString },
        playbackStartNavigation: DulcetPlaybackStartNavigation = .platformDefault,
        localNetworkAccess: (any DulcetLocalNetworkAccessProbing)? = nil,
        librarySession: DulcetLibrarySession? = nil,
        reconnectDelays: any DulcetDelayScheduling = DulcetTaskDelayScheduler(),
        acceptServerIdentity: @escaping @MainActor (String, String) -> Bool = { _, _ in true },
        readServerIdentity: @escaping @MainActor (String) -> String? = { _ in "" },
        seedServerIdentity: @escaping @MainActor (String, String) -> Bool = { _, _ in true },
        readSavedPrincipal: @escaping @MainActor (String) -> (serverURL: String, username: String)? = { _ in nil },
        checkLibrary: DulcetLibraryCheck? = nil,
        libraryQuestionAnswered: @escaping @MainActor (String) -> Void = { _ in },
        identityPolicy: DulcetAccountIdentityPolicy = .exact,
        countAccountDownloads: (@MainActor (String) -> Int?)? = nil,
        countAccountPendingChanges: (@MainActor (String) -> Int64?)? = nil,
        removeSavedAccountData: (@MainActor (String, @MainActor () -> Int64) async -> Bool)? = nil,
        prepareSavedServerRoutes: (@MainActor (String) -> Void)? = nil
    ) {
        self.acceptServerIdentity = acceptServerIdentity
        self.readServerIdentity = readServerIdentity
        self.seedServerIdentity = seedServerIdentity
        self.readSavedPrincipal = readSavedPrincipal
        self.checkLibrary = checkLibrary
        self.libraryQuestionAnswered = libraryQuestionAnswered
        self.identityPolicy = identityPolicy
        self.countAccountDownloads = countAccountDownloads
        self.countAccountPendingChanges = countAccountPendingChanges
        self.removeSavedAccountData = removeSavedAccountData
        self.prepareSavedServerRoutes = prepareSavedServerRoutes
        self.reconnectDelays = reconnectDelays
        self.connector = connector
        self.librarySession = librarySession
        reconnectForeground = librarySession?.isForeground ?? true
        self.localNetworkAccess = localNetworkAccess
        self.playbackStartNavigation = playbackStartNavigation
        latestPlaybackPresentation = playbackController?.currentPresentation ?? .unavailable
        self.credentialStore = credentialStore
        self.libraryBrowser = libraryBrowser
        self.artworkFetcher = artworkFetcher
        self.serverSearch = serverSearch
        self.playbackController = playbackController
        self.downloadController = downloadController
        self.accountRemovalTimeout = accountRemovalTimeout
        self.searchDebounce = searchDebounce
        self.libraryRefreshCadence = libraryRefreshCadence
        self.libraryRefreshScheduler = libraryRefreshScheduler
        self.providerInstanceIDFactory = providerInstanceIDFactory
        providerInstanceID = (credentialStore as? any DulcetProviderInstanceCredentialStoring)?
            .providerInstanceID
        currentSnapshot = Self.snapshot(
            state: .accountConnectIdle,
            form: initialRequest,
            status: .idle
        )
        playbackController?.setPresentationHandler { [weak self] presentation in
            self?.receivePlaybackPresentation(presentation)
        }
        librarySession?.onConnectionEnvironmentChanged = { [weak self] foreground, reachable in
            guard let self else { return }
            let returnedToFront = foreground && !self.reconnectForeground
            if returnedToFront { self.reconnectRetryDelay = .seconds(2) }
            let wasHere = self.reconnectForeground && self.reconnectReachable
            self.reconnectForeground = foreground
            self.reconnectReachable = reachable
            self.playbackController?.setNetworkAvailable(reachable)
            if foreground && self.awaitingProtectedDataRestore {
                self.restoreAfterProtectedDataAvailable()
            }
            if returnedToFront && reachable { self.playbackController?.drainPendingPlays() }
            if !foreground || !reachable { self.cancelReconnectRetry() }
            if !wasHere { self.looksAgainAfterRefusal() }
        }
        playbackController?.setAuthenticationFailureHandler { [weak self] in self?.signInRefused() }
        downloadController?.setAuthenticationFailureHandler { [weak self] in self?.signInRefused(readingLibrary: true) }
        librarySession?.onSignInRefused = { [weak self] in self?.signInRefused(readingLibrary: true) }
        librarySession?.onServerIdentityChanged = { [weak self] in self?.handleServerIdentityChanged() }
        downloadController?.setServerIdentityChangedHandler { [weak self] in self?.handleServerIdentityChanged() }
        librarySession?.onServerConnectionChanged = { [weak self] available in
            self?.playbackController?.setServerAvailable(available)
            if available { self?.downloadController?.serverAnswered() }
        }
        librarySession?.onFreshServerAnswer = { [weak self] in
            self?.downloadController?.serverAnswered()
        }
        librarySession?.onServerAnswersAgain = { [weak self] in
            self?.playbackController?.serverAnswersAgain()
            self?.downloadController?.serverAnswersAgain()
        }
        librarySession?.onArtworkOwnerSeen = { [weak self] owner, key in
            self?.rememberArtworkKey(key, for: owner)
        }
        librarySession?.onTracksSeen = { [weak self] tracks in
            self?.restoreQueue(from: tracks)
            self?.downloadController?.refreshWaitingAlbums()
        }
        downloadController?.setStatusHandler { [weak self] id, state in
            self?.receiveDownloadState(state, for: id)
        }
        downloadController?.setStateRefreshHandler { [weak self] in
            self?.librarySession?.reader?.downloadsChanged()
            self?.playbackController?.localMediaChanged()
            self?.readDownloadMarksAgain()
        }
        downloadController?.setMissingFilesHandler { [weak self] count in
            guard count > 0 else { return }
            self?.librarySession?.post(DulcetStrings.missingDownloadsNotice(count: count))
        }
        downloadController?.setDownloadStoppedNoticeHandler { [weak self] in
            self?.librarySession?.post(DulcetStrings.downloadStoppedNotice)
        }
        restoreSavedAccount(fallbackForm: initialRequest, publishResult: false)
    }

    #if os(iOS)
    deinit {
        for observer in protectedDataObservers { NotificationCenter.default.removeObserver(observer) }
    }

    private func observeProtectedDataAvailability() {
        guard protectedDataObservers.isEmpty else { return }
        let center = NotificationCenter.default
        for name in [
            UIApplication.protectedDataDidBecomeAvailableNotification,
            UIApplication.willEnterForegroundNotification,
        ] {
            protectedDataObservers.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.restoreAfterProtectedDataAvailable() }
            })
        }
    }
    #endif

    private func endProtectedDataWait() {
        awaitingProtectedDataRestore = false
        #if os(iOS)
        for observer in protectedDataObservers { NotificationCenter.default.removeObserver(observer) }
        protectedDataObservers = []
        #endif
    }

    private func restoreAfterProtectedDataAvailable() {
        guard awaitingProtectedDataRestore,
              accountRemovalStatus == .idle,
              pendingConnection == nil,
              !addingServer,
              switchingToServerID == nil,
              !currentSnapshot.accountConnection.isConnected,
              currentSnapshot.accountConnection != .connecting else { return }
        restoreSavedAccount(fallbackForm: currentSnapshot.accountForm, publishResult: true)
    }

    private func restoreSavedAccount(fallbackForm: DulcetAccountConnectRequest, publishResult: Bool) {
        func apply(
            _ state: DulcetPresentationState,
            _ destination: DulcetSidebarDestination,
            _ form: DulcetAccountConnectRequest,
            _ status: DulcetAccountConnectionStatus
        ) {
            if publishResult {
                publish(state: state, destination: destination, form: form, status: status)
            } else {
                currentSnapshot = Self.snapshot(state: state, destination: destination, form: form, status: status)
            }
        }
        let restored: DulcetAccountConnectRequest?
        do {
            restored = try credentialStore?.load()
            if let scoped = credentialStore as? any DulcetProviderInstanceCredentialStoring {
                providerInstanceID = scoped.providerInstanceID
            }
        } catch let error as DulcetCredentialStoreError where error.isInteractionNotAllowed {
            // Started before the phone's first unlock: the Keychain is not readable yet, not gone.
            savedServerName = nil
            awaitingProtectedDataRestore = true
            #if os(iOS)
            observeProtectedDataAvailability()
            #endif
            return
        } catch {
            endProtectedDataWait()
            savedServerName = nil
            let failure = DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(
                kind: .credentialPersistenceFailed,
                serverName: "Music server",
                persistenceOperation: .load
            ))
            // A device set up from a backup has the account's library but not its Keychain entry.
            let remembered = error as? DulcetCredentialStoreError == .credentialMissing
                ? providerInstanceID.flatMap(readSavedPrincipal).map(Self.requestWithoutPassword) : nil
            apply(.accountErrorPersistence, .settings, remembered ?? fallbackForm, .failed(failure))
            return
        }
        #if os(iOS)
        if restored == nil, credentialStore != nil, !UIApplication.shared.isProtectedDataAvailable {
            // UserDefaults can read empty before first unlock, so nil here means "not yet".
            savedServerName = nil
            awaitingProtectedDataRestore = true
            observeProtectedDataAvailability()
            return
        }
        #endif
        let waited = awaitingProtectedDataRestore
        endProtectedDataWait()
        if waited { onProtectedDataAvailable?() }
        guard let restored else { savedServerName = nil; return }
        passwordFrom = providerInstanceID
        if let providerInstanceID,
           let savedIdentity = (credentialStore as? any DulcetSavedServerCredentialStoring)?.serverIdentity,
           !savedIdentity.isEmpty {
            _ = seedServerIdentity(providerInstanceID, savedIdentity)
        }
        let serverName = Self.savedServerName(for: restored.serverURL)
        savedServerName = serverName
        if let librarySession, let providerInstanceID {
            librarySession.onSavedReconnectRequested = { [weak self] in self?.requestSavedReconnect() }
            librarySession.open(
                account: Self.readerAccount(
                    request: restored,
                    normalizedServerURL: restored.serverURL,
                    providerInstanceID: providerInstanceID
                ),
                mode: .deviceOnly
            )
        }
        if librarySession?.isAvailable == true, providerInstanceID != nil {
            apply(.libraryBrowse, .listenNow, restored, .saved(serverName: serverName))
        } else {
            apply(.accountSavedDisconnected, .settings, restored, .saved(serverName: serverName))
        }
        if let providerInstanceID {
            let account = DulcetPlaybackAccount(
                providerInstanceID: providerInstanceID,
                normalizedServerURL: restored.serverURL,
                username: restored.username,
                password: restored.password,
                allowLocalHTTP: restored.allowLocalHTTP,
                credentialGeneration: credentialStore?.credentialGeneration ?? 0
            )
            // Reconcile downloads first so playback restores its saved queue against the new binding.
            downloadController?.configure(account: account)
            playbackController?.configureOffline(account: account)
        }
        savedReconnectEnabled = true
        requestSavedReconnect()
        if currentSnapshot.accountConnection == .connecting { setSavedConnectionPending(true, triesAgain: false) }
    }

    /// The first sign-in after opening the app. Until it ends, songs read as they will once it
    /// has, and one tapped now waits for it. Once the server is known to be away, a song tapped
    /// then is not kept waiting, but one that already waits goes on waiting for the next try.
    private func setSavedConnectionPending(_ pending: Bool, triesAgain: Bool) {
        guard pending != savedConnectionPending || triesAgain != savedConnectionTriesAgain else { return }
        if pending != savedConnectionPending { librarySession?.setConnectionPending(pending) }
        savedConnectionPending = pending
        savedConnectionTriesAgain = triesAgain
        playbackController?.setConnectionPending(pending, triesAgain: triesAgain)
    }

    private func noteSavedConnection(_ status: DulcetAccountConnectionStatus) {
        guard savedConnectionPending || savedConnectionTriesAgain, status != .connecting else { return }
        setSavedConnectionPending(false, triesAgain: reconnectWillRepeat && savedReconnectEnabled)
    }

    private func cancelReconnectRetry() {
        reconnectRetry?.cancel()
        reconnectRetry = nil
    }

    public func prepareForExternalPlayback() {
        if awaitingProtectedDataRestore { restoreAfterProtectedDataAvailable() }
        guard !openAccount.status.isConnected,
              currentSnapshot.accountConnection != .connecting,
              accountRemovalStatus == .idle,
              let credentialStore,
              let account = librarySession?.account,
              (credentialStore as? any DulcetProviderInstanceCredentialStoring)?.providerInstanceID == account.providerInstanceID,
              let saved = try? credentialStore.load() else { return }
        cancelReconnectRetry()
        submitActive(saved)
    }

    public func reconnectOpenAccount() -> Bool {
        guard accountBehindForm != nil else { return false }
        prepareForExternalPlayback()
        return true
    }

    private func submitActive(_ saved: DulcetAccountConnectRequest, automatic: Bool = false, quiet: Bool = false) {
        guard pendingConnection == nil else { return }
        // It takes the place of a form that was begun. Beside one, it would be saved as the sign-in of the account typed there.
        if accountBehindForm?.reconnects == true { savedReconnectEnabled = true }
        accountBehindForm = nil
        addingServer = false
        switchingToServerID = nil
        passwordFrom = providerInstanceID
        submit(saved, inPlace: true, automatic: automatic, quiet: quiet)
    }

    private func requestSavedReconnect(quietly: Bool = false) {
        guard savedReconnectEnabled, reconnectForeground, reconnectReachable,
              pendingConnection == nil, accountRemovalStatus == .idle,
              !currentSnapshot.accountConnection.isConnected,
              currentSnapshot.accountConnection != .connecting else { return }
        cancelReconnectRetry()
        guard !formIsRefused else { looksAgainAfterRefusal(); return }
        submit(submission(currentSnapshot.accountForm), inPlace: true, automatic: true, quiet: quietly)
    }

    /// A refusal may be over: a password can be good again, a proxy may have been in the way, and on an open network anybody can make a
    /// server seem to say that this device was removed. So the saved sign-in is tried unseen when somebody comes back here, or the
    /// network does; the refusal, and the way out of it, stay until it got in. Over HTTPS a device's own key that was refused is over.
    private func looksAgainAfterRefusal() {
        let form = currentSnapshot.accountForm
        guard activeAccountIsRefused, reconnectForeground, reconnectReachable, pendingConnection == nil, accountRemovalStatus == .idle,
              let saved = savedSignIn(for: form), !saved.holdsDeviceKey || !saved.serverURL.lowercased().hasPrefix("https://") else { return }
        refusalLook?.cancel()
        refusalLook = Task { [weak self] in
            guard let self, await answer(to: saved, from: providerInstanceID) == .isIn, !Task.isCancelled,
                  // Not over something that was typed meanwhile.
                  savedSignIn(for: currentSnapshot.accountForm) == saved else { return }
            savedReconnectEnabled = true
            submitActive(saved, automatic: true, quiet: true)
        }
    }

    private func retrySavedReconnect(after failure: DulcetAccountFailurePresentation) {
        guard savedReconnectEnabled, reconnectForeground, reconnectReachable,
              let floor = failure.automaticRetryFloor else { return }
        cancelReconnectRetry()
        let wait = max(reconnectRetryDelay, min(floor, .seconds(300)))
        // Only while the app is open: whoever waits for the server sees its music soon after it is back.
        reconnectRetryDelay = min(reconnectRetryDelay * 2, .seconds(15))
        reconnectRetry = reconnectDelays.schedule(after: wait) { [weak self] in
            self?.requestSavedReconnect(quietly: true)
        }
    }

    public func setSnapshotHandler(
        _ handler: @escaping @MainActor (DulcetSnapshot) -> Void
    ) {
        snapshotHandler = handler
    }

    func continueQueue(_ intent: DulcetQueueEditIntent) -> Bool {
        guard !removingActiveAccount, case .goOn = intent else { return false }
        return (playbackController as? any DulcetQueueEditing)?.edit(intent) == true
    }

    public func send(_ action: DulcetPresentationAction) {
        if case let .editQueue(intent) = action, case .goOn = intent {
            _ = continueQueue(intent)
            return
        }
        if accountRemovalStatus == .removing {
            // A keystroke is not answered with a snapshot: republishing would put the field's
            // previous value back under the person's cursor.
            if case .editAccountForm = action { return }
            snapshotHandler?(currentSnapshot)
            return
        }
        switch action {
        case let .selectDestination(destination):
            switch destination {
            case .settings:
                cancelLibraryBrowse()
                cancelSearchRequest()
                publish(
                    state: currentSnapshot.accountConnection == .connecting
                        ? .accountConnecting
                        : currentSnapshot.state.accountState(
                            rendering: currentSnapshot.accountConnection
                        ),
                    destination: .settings,
                    form: currentSnapshot.accountForm,
                    status: currentSnapshot.accountConnection
                )
            case .listenNow:
                cancelSearchRequest()
                publish(state: .libraryBrowse, destination: .listenNow, form: currentSnapshot.accountForm, status: currentSnapshot.accountConnection)
            case .radio:
                cancelSearchRequest()
                publish(state: .libraryBrowse, destination: .radio, form: currentSnapshot.accountForm, status: currentSnapshot.accountConnection)
            case .library, .browse:
                cancelSearchRequest()
                openLibrary(reason: .entered)
            case .search:
                cancelLibraryBrowse()
                openSearch()
            case .nowPlaying:
                cancelLibraryBrowse()
                cancelSearchRequest()
                receivePlaybackPresentation(
                    playbackController?.currentPresentation ?? .unavailable,
                    selectNowPlaying: true
                )
            }
        case let .updateSearchQuery(query):
            updateSearchQuery(query)
        case let .loadMoreSearchResults(kind):
            loadMoreSearchResults(kind)
        case .retrySearch:
            startInitialSearch(debounce: false, destination: currentSnapshot.selectedDestination)
        case let .activateSearchResult(id):
            activateSearchResult(id)
        case let .selectAlbum(id):
            guard currentSnapshot.selectedDestination == .library,
                  libraryAlbums.contains(where: { $0.id == id }) else { return }
            presentAlbum(id, loadingTracks: true)
        case .retryAlbumTracks:
            guard let album = currentSnapshot.selectedAlbum else { return }
            presentAlbum(album.id, loadingTracks: true)
        case let .playLibrary(shuffle):
            playLibrary(shuffle: shuffle)
        case let .playAlbum(id, shuffle):
            guard let album = currentSnapshot.albums.first(where: { $0.id == id }),
                  !album.tracks.isEmpty else { return }
            beginPlayback(DulcetPlaybackQueueIntent(
                tracks: album.tracks,
                sourceKind: .album,
                sourceID: album.id,
                sourceDisplayName: album.title,
                startIndex: shuffle ? nil : 0,
                shuffle: shuffle
            ))
        case let .activateTrack(albumID, trackID):
            guard let album = currentSnapshot.albums.first(where: { $0.id == albumID }),
                  let index = album.tracks.firstIndex(where: { $0.id == trackID }) else { return }
            beginPlayback(DulcetPlaybackQueueIntent(
                tracks: album.tracks,
                sourceKind: .album,
                sourceID: album.id,
                sourceDisplayName: album.title,
                startIndex: index,
                isSongChosen: true,
                shuffle: false
            ))
        case let .downloadTrack(id):
            guard providerInstanceID != nil,
                  let track = libraryAlbums.lazy.flatMap(\.tracks).first(where: { $0.id == id }),
                  canDownload else { return }
            downloadController?.requestDownload(track)
        case let .downloadNow(track):
            guard providerInstanceID != nil,
                  track.availability == .playable,
                  canDownload else { return }
            downloadController?.downloadNow(track)
        case let .requestDownload(track):
            guard providerInstanceID != nil,
                  track.availability == .playable,
                  canDownload else { return }
            downloadController?.requestDownload(track)
        case let .removeDownloads(ids):
            guard downloadController?.downloadsEnabled == true,
                  !ids.isEmpty else { return }
            let outcome = downloadController?.removeDownloads(ids)
            if let outcome,
               outcome.removedRawIDs.isEmpty,
               outcome.deferredProtectedRawIDs.isEmpty,
               !outcome.retainedByAutomaticRawIDs.isEmpty {
                librarySession?.post(DulcetStrings.downloadKeptByAutomatic)
            }
        case .verifyStoredDownloads:
            downloadController?.verifyStoredFiles()
        case let .playbackControl(intent):
            playbackController?.send(intent)
        case let .showAlbum(id):
            // Navigation, not a reason to re-read: the same path an album search result takes.
            cancelSearchRequest()
            openLibrary(reason: .entered, selecting: .album(id))
        case let .showArtist(id):
            cancelSearchRequest()
            openLibrary(reason: .entered, selecting: .artist(id))
        case let .editQueue(intent):
            guard let editor = playbackController as? any DulcetQueueEditing else { return }
            // Adding to an empty player plays the tracks instead: that is its own feedback.
            // What a service has found later goes in without a word, as what a list goes on with.
            if case .place = intent { editor.edit(intent); return }
            if case let .move(entryID, toIndex) = intent,
               let nowPlaying = playbackController?.currentPresentation.nowPlaying,
               let current = nowPlaying.currentEntryIndex {
                let from = nowPlaying.queueEntries.firstIndex { $0.id == entryID }
                if (from != nil && from! <= current) || toIndex <= current
                    || !nowPlaying.queueEntries.indices.contains(toIndex) {
                    return
                }
            }
            let addsToAQueue = playbackController?.currentPresentation.nowPlaying != nil
            if !editor.edit(intent) {
                if case .move = intent { return }
                if case .moveEntries = intent { return }
                // Said out loud on the next publication: a swipe or a drag that changed nothing
                // must not look as if it worked.
                refusedQueueEdits += 1
                receivePlaybackPresentation(latestPlaybackPresentation)
            } else if addsToAQueue, let confirmation = confirmation(for: intent) {
                queueEditConfirmation = confirmation
                receivePlaybackPresentation(latestPlaybackPresentation)
            }
        case let .setSleepTimer(choice):
            (playbackController as? any DulcetSleepTimerControlling)?.setSleepTimer(choice)
        case .reportRefusedQueueEdit:
            refusedQueueEdits += 1
            receivePlaybackPresentation(latestPlaybackPresentation)
        case let .editAccountForm(form):
            accountFormEdited(form)
        case let .submitAccountConnection(request):
            guard pendingConnection == nil else { return }
            let request = submission(request)
            if currentSnapshot.accountConnection == .connecting, request == currentSnapshot.accountForm,
               !reconnectRetryRunsQuietly {
                return // A manual reconnect joins the negotiation already running.
            }
            // Reconnect pressed while a timer retry runs unseen replaces it, so the person's attempt
            // is shown and its failure is told as a manual one.
            cancelReconnectRetry()
            // Another server isn't tried again by itself: it would go on as if it were the open account, and what was wrong would be gone.
            if savedServerName != nil, formIsOpenAccounts { savedReconnectEnabled = true }
            localNetworkRetryUsed = false
            // Reconnect pressed on a library or search screen the reader is already drawing
            // connects where the person is: the screens keep their rows and go live in place.
            let destination = currentSnapshot.selectedDestination
            // Not with another sign-in: the account page says how that ends, also to whoever has closed it.
            submit(request, inPlace: readerOwnsLibrary && accountBehindForm == nil && (destination == .library || destination == .search))
        case .cancelAccountConnection:
            // On the way to another saved server: back to the account that is open here.
            if currentSnapshot.accountConnection == .connecting, let account = accountBehindForm, !addingServer, !formIsOpenAccounts {
                returnToOpenAccount(account)
            } else {
                cancelActiveSubmission()
                // A changed sign-in somebody has cancelled isn't tried again by itself.
                if accountBehindForm != nil { savedReconnectEnabled = false }
            }
        case .removeAccount:
            signOut(discarding: 0) { _ in }
        case .dismissAccountRemovalFailure:
            dismissAccountRemovalFailure()
        case let .playTracks(intent):
            guard !intent.tracks.isEmpty else { return }
            beginPlayback(intent)
        }
    }

    private func cancelActiveSubmission() {
        guard currentSnapshot.accountConnection == .connecting else { return }
        cancelReconnectRetry()
        cancelLocalNetworkWatch()
        generation += 1
        let operation = activeOperation
        activeOperation = nil
        operation?.cancel()
        reconnectWillRepeat = false
        var form = currentSnapshot.accountForm
        if switchingToServerID != nil, switchingToServerID != providerInstanceID {
            switchingToServerID = nil
            let saved = savedForForm
            passwordFrom = saved == nil ? nil : providerInstanceID
            form = saved ?? providerInstanceID.flatMap(readSavedPrincipal).map(Self.requestWithoutPassword) ?? .empty
            if saved == nil { savedReconnectEnabled = false }
        }
        // A key that came for this try and isn't saved ends with it; the field is left for a password.
        let isSaved = !form.holdsDeviceKey || savedKeys()?.contains { $0.password == form.password } ?? true
        publishSavedAccountOrIdle(form: isSaved ? form
            : .init(serverURL: form.serverURL, username: form.username, password: "", allowLocalHTTP: form.allowLocalHTTP))
        endDroppedKeys()
    }

    /// Only a password filled from the Keychain belongs to a saved account, even if somebody types the same one.
    private var passwordFrom: String?
    private var selectedID: String? { addingServer ? nil : switchingToServerID ?? providerInstanceID }

    private func submission(_ form: DulcetAccountConnectRequest) -> DulcetAccountConnectRequest {
        if let saved = savedSignIn(for: form) {
            passwordFrom = selectedID
            return saved
        }
        if form.password != currentSnapshot.accountForm.password { passwordFrom = nil }
        return form
    }

    private struct SavedAuthentication {
        let request: DulcetAccountConnectRequest
        let submittedRequest: DulcetAccountConnectRequest
        let providerInstanceID: String
    }
    private enum SavedAuthenticationFailure: Error { case superseded }

    private func savedAuthentication(for request: DulcetAccountConnectRequest) -> SavedAuthentication? {
        guard let providerInstanceID, let saved = try? credentialStore?.load() else { return nil }
        return SavedAuthentication(request: saved, submittedRequest: request, providerInstanceID: providerInstanceID)
    }

    private func adoptAuthenticatedAccount(
        _ proof: SavedAuthentication?,
        account: DulcetConnectedAccountSummary,
        request: DulcetAccountConnectRequest,
        instanceID: String
    ) throws -> Bool {
        guard let proof else { return false }
        guard proof.providerInstanceID == instanceID,
            providerInstanceID == proof.providerInstanceID,
            let credentialStore, try credentialStore.load() == proof.request
        else { throw SavedAuthenticationFailure.superseded }
        if let scoped = credentialStore as? any DulcetProviderInstanceCredentialStoring,
           scoped.providerInstanceID != proof.providerInstanceID { throw SavedAuthenticationFailure.superseded }
        let previous = DulcetPlaybackAccount(providerInstanceID: instanceID,
            normalizedServerURL: proof.request.serverURL, username: proof.request.username,
            password: proof.request.password, allowLocalHTTP: proof.request.allowLocalHTTP,
            credentialGeneration: credentialStore.credentialGeneration)
        let confirmed = DulcetPlaybackAccount(providerInstanceID: instanceID,
            normalizedServerURL: account.normalizedServerURL, username: request.username,
            password: request.password, allowLocalHTTP: request.allowLocalHTTP,
            credentialGeneration: credentialStore.credentialGeneration)
        let submitted = DulcetPlaybackAccount(providerInstanceID: instanceID,
            normalizedServerURL: proof.submittedRequest.serverURL, username: proof.submittedRequest.username,
            password: proof.submittedRequest.password, allowLocalHTTP: proof.submittedRequest.allowLocalHTTP,
            credentialGeneration: credentialStore.credentialGeneration)
        if proof.request.username == request.username { return true }
        guard proof.request.username == proof.submittedRequest.username,
              proof.request.password == proof.submittedRequest.password else { return false }
        // The core commits aliases before Keychain replacement. Both spellings remain valid
        // in this epoch if saving credentials is interrupted; a real rebind drops the aliases.
        if let downloadController {
            guard downloadController.hasSameMediaOrigin(first: previous, second: submitted),
                downloadController.hasSameMediaOrigin(first: previous, second: confirmed)
            else { return false }
            guard try downloadController.adoptAuthenticatedAccount(previous: previous, confirmed: confirmed) else { return false }
        } else {
            guard playbackController?.hasSameMediaOrigin(first: previous, second: submitted) == true,
                playbackController?.hasSameMediaOrigin(first: previous, second: confirmed) == true
            else { return false }
        }
        _ = playbackController?.adoptAuthenticatedAccount(previous: previous, confirmed: confirmed)
        return true
    }

    private func prepareMediaOwnership(
        _ proof: SavedAuthentication?,
        account: DulcetConnectedAccountSummary,
        request: DulcetAccountConnectRequest,
        instanceID: String
    ) throws {
        if try adoptAuthenticatedAccount(proof, account: account,
            request: request, instanceID: instanceID) { return }
        let stored: DulcetAccountConnectRequest?
        // With no Keychain entry there is no earlier spelling of the username to carry over.
        do { stored = try credentialStore?.load() } catch DulcetCredentialStoreError.credentialMissing { return }
        guard let saved = stored, saved.username != request.username else { return }
        let previous = DulcetPlaybackAccount(providerInstanceID: instanceID,
            normalizedServerURL: saved.serverURL, username: saved.username, password: saved.password,
            allowLocalHTTP: saved.allowLocalHTTP,
            credentialGeneration: credentialStore?.credentialGeneration ?? 0)
        let confirmed = DulcetPlaybackAccount(providerInstanceID: instanceID,
            normalizedServerURL: account.normalizedServerURL, username: request.username,
            password: request.password, allowLocalHTTP: request.allowLocalHTTP,
            credentialGeneration: credentialStore?.credentialGeneration ?? 0)
        if let downloadController {
            try downloadController.replaceUnconfirmedAccount(previous: previous, confirmed: confirmed)
        } else {
            playbackController?.disconnect()
        }
    }

    /// §16.14: until a reconnect reads the epoch, every screen says offline. A timer retry is one
    /// the person did not ask for, every 2 s doubling to 60 s, so Account draws it as the saved,
    /// offline account rather than as Connecting: its rows keep their places and stay enabled, and
    /// focus stays where the person put it. Each flip used to move the Connections row by a whole
    /// section under a finger and disable the row under remote focus. The snapshot still says
    /// `.connecting`, which every guard on a running attempt reads.
    public var quietReconnectServerName: String? {
        guard reconnectRetryRunsQuietly, currentSnapshot.accountConnection == .connecting else { return nil }
        return savedServerName
    }

    /// The server didn't take this account's sign-in. A page can be refused by something in front of the server too, so for one of
    /// those the saved sign-in is tried once more, once a minute at most, and what that finds counts.
    private func signInRefused(readingLibrary: Bool = false) {
        guard accountRemovalStatus == .idle, pendingConnection == nil, currentSnapshot.accountConnection != .connecting, !activeAccountIsRefused else { return }
        let saved = try? credentialStore?.load()
        let hasOwnKey = saved?.holdsDeviceKey == true
        let checkedLately = keyChecked.map { $0.duration(to: .now) <= .seconds(60) } ?? false
        // Not while another server is being picked or typed in: there it would be taken for that one, and take the place of what is typed.
        let canCheck = saved != nil && (hasOwnKey || readingLibrary) && !checkedLately && switchingToServerID == nil && !addingServer
            && accountBehindForm == nil
        // Asked a moment ago, and it got in: this refusal is about something else.
        if !canCheck, readingLibrary || (checkedLately && currentSnapshot.accountConnection.isConnected) { return }
        cancelReconnectRetry()
        // Signing in once more tells whether this device was removed or only has to sign in again.
        if canCheck, let saved {
            keyChecked = .now
            submitActive(saved)
            return
        }
        let failure = DulcetAccountErrorPresenter.presentation(for: .init(
            kind: .invalidCredentials, serverName: savedServerName ?? "", hasOwnKey: hasOwnKey))
        if let account = accountBehindForm {
            // It is said once the page with the other form closes.
            if account.form == saved {
                accountBehindForm?.form = .init(serverURL: account.form.serverURL, username: account.form.username, password: "",
                                                allowLocalHTTP: account.form.allowLocalHTTP)
                accountBehindForm?.passwordFrom = nil
            }
            accountBehindForm?.status = .failed(failure)
            return
        }
        publishInPlace(status: .failed(failure), form: openForPassword(currentSnapshot.accountForm, after: failure))
    }

    private var savedForForm: DulcetAccountConnectRequest? {
        guard !addingServer else { return nil }
        if let store = credentialStore as? any DulcetSavedServerCredentialStoring {
            return selectedID.flatMap { try? store.load(providerInstanceID: $0) }
        }
        return try? credentialStore?.load()
    }

    /// A saved password that was refused doesn't stay in its field: whoever comes to sign in again only has to type the new one.
    private func openForPassword(_ form: DulcetAccountConnectRequest, after failure: DulcetAccountFailurePresentation) -> DulcetAccountConnectRequest {
        guard failure.kind == .invalidCredentials || failure.kind == .serverIdentityChanged, savedForForm == form else { return form }
        passwordFrom = nil
        return .init(serverURL: form.serverURL, username: form.username, password: "", allowLocalHTTP: form.allowLocalHTTP)
    }

    /// Sign In Again with nothing typed tries what is saved once more: the refusal may have been a proxy's, or a machine's in between.
    private func savedSignIn(for form: DulcetAccountConnectRequest) -> DulcetAccountConnectRequest? {
        guard form.password.isEmpty, formIsRefused || savedAddressHasAnotherServer, let saved = savedForForm,
              saved.serverURL == form.serverURL, saved.username == form.username else { return nil }
        return saved
    }
    public func canTrySavedSignIn(_ form: DulcetAccountConnectRequest) -> Bool { savedSignIn(for: form) != nil }

    /// The password field is empty then as well: who changed servers types it, everybody else goes home or tries again.
    private var savedAddressHasAnotherServer: Bool {
        guard case let .failed(failure) = currentSnapshot.accountConnection else { return false }
        return failure.kind == .serverIdentityChanged
    }

    private var formIsRefused: Bool {
        guard case let .failed(failure) = currentSnapshot.accountConnection else { return false }
        return failure.kind == .invalidCredentials || failure.kind == .deviceRemoved
    }
    private var activeAccountIsRefused: Bool { savedServerName != nil && hasRemovableAccount && formIsRefused }
    public var offersSignOutWhileRefused: Bool { accountRemovalStatus == .idle && activeAccountIsRefused }

    /// The active account is saved (connected, offline or refused), and not mid-way to another server.
    private var hasRemovableAccount: Bool {
        formIsOpenAccounts && (currentSnapshot.accountConnection.isConnected || savedServerName != nil)
    }
    public var canSignOut: Bool { accountRemovalStatus == .idle && hasRemovableAccount }

    public var savedServers: [DulcetSavedServer] {
        guard let store = credentialStore as? any DulcetSavedServerCredentialStoring else { return [] }
        return store.savedProviderInstanceIDs.compactMap { id in
            guard let request = savedRecord(id, in: store).request else { return nil }
            return DulcetSavedServer(id: id, serverURL: request.serverURL,
                                     username: request.username, isActive: id == providerInstanceID)
        }
    }

    private enum SavedRecord {
        case found(DulcetAccountConnectRequest)
        /// The Keychain has no entry: Keychain entries stay behind when a backup moves to another
        /// device. The request is what the database knows of the account, without a password.
        case missing(DulcetAccountConnectRequest?)
        /// The Keychain is locked or failed. The entry may well be there, so nothing may replace it.
        case unreadable

        var request: DulcetAccountConnectRequest? {
            switch self {
            case let .found(request): request
            case let .missing(request): request
            case .unreadable: nil
            }
        }
    }

    private func savedRecord(_ id: String, in store: any DulcetSavedServerCredentialStoring) -> SavedRecord {
        do { return .found(try store.load(providerInstanceID: id)) }
        catch DulcetCredentialStoreError.credentialMissing {
            return .missing(readSavedPrincipal(id).map(Self.requestWithoutPassword))
        } catch { return .unreadable }
    }

    private static func requestWithoutPassword(_ principal: (serverURL: String, username: String)) -> DulcetAccountConnectRequest {
        DulcetAccountConnectRequest(serverURL: principal.serverURL, username: principal.username, password: "",
                                    allowLocalHTTP: principal.serverURL.lowercased().hasPrefix("http://"))
    }

    public func addServer() { willTry(.init(.empty, isAnother: true)) }

    public func besideSaved(_ joined: DulcetAccountConnectRequest) async -> DulcetJoinedAccount {
        guard let store = credentialStore as? any DulcetSavedServerCredentialStoring else { return .init(joined) }
        // The one that is open first.
        let ids = store.savedProviderInstanceIDs.filter { $0 == providerInstanceID } + store.savedProviderInstanceIDs.filter { $0 != providerInstanceID }
        let here = ids.compactMap { id -> (id: String, saved: DulcetAccountConnectRequest, address: DulcetJoinedAddress)? in
            guard let saved = savedRecord(id, in: store).request else { return nil }
            let known = readServerIdentity(id) ?? ""
            let identity = known.isEmpty ? (try? store.serverIdentity(providerInstanceID: id)) ?? "" : known
            return (id, saved, identityPolicy.joinedAddress(saved, identity, joined))
        }
        if let match = here.first(where: { $0.address == .same }) { return .init(joined, savedID: match.id) }
        let alternate = here.first { $0.address == .saved }
        if let (id, saved, _) = alternate {
            // A saved address without http or https in front means https, and may fall back to plain http only where the new one is plain too.
            let back = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: joined.username, password: joined.password,
                                                   allowLocalHTTP: saved.allowLocalHTTP && joined.allowLocalHTTP)
            // A busy one isn't gone: beside it there would be a second account, away from the music.
            if await answer(to: back) != .no { return .init(joined, request: back, savedID: id) }
        }
        return .init(joined, isAnother: !ids.isEmpty, staysAt: (alternate ?? here.first { $0.address == .savedIsPlain })?.saved.serverURL)
    }
    private enum SignInAnswer { case isIn, busy, no }
    /// What an account's sign-in gets as it is, without a change here. The connector sends a device's own key only to the server that gave it.
    private func answer(to request: DulcetAccountConnectRequest, from id: String? = nil) async -> SignInAnswer {
        let answer = JoinAnswer<SignInAnswer>()
        let operation = connects(request, from: id) { outcome in
            switch outcome {
            case .connected: answer.give(.success(.isIn))
            // Busy, not a gateway that can't reach it: that road leads nowhere.
            case let .failed(failure): answer.give(.success(failure.automaticRetryFloor != nil && failure.kind == .knownServerError ? .busy : .no))
            }
        }
        let limit = Task { try await Task.sleep(for: .seconds(10)); answer.give(.success(.no)); operation?.cancel() }
        defer { limit.cancel() }
        return (try? await answer.wait()) ?? .no
    }
    public func willTry(_ account: DulcetJoinedAccount) {
        guard accountRemovalStatus == .idle, pendingConnection == nil else { return }
        leaveSavedAccountForm()
        addingServer = account.isAnother
        switchingToServerID = account.savedID
        if let id = account.savedID { prepareSavedServerRoutes?(id) }
        remember(account.joined)
        publish(state: .accountConnectIdle, form: account.request, status: .idle)
    }

    private func connects(_ request: DulcetAccountConnectRequest, from id: String?,
                          completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void) -> (any DulcetAccountConnectOperation)? {
        guard let id,
              let store = credentialStore as? any DulcetSavedServerCredentialStoring else {
            return connector.connect(request, completion: completion)
        }
        func refuse(_ kind: DulcetAccountFailureKind) -> (any DulcetAccountConnectOperation)? {
            completion(.failed(DulcetAccountErrorPresenter.presentation(for: .init(
                kind: kind, serverName: Self.savedServerName(for: request.serverURL), persistenceOperation: .load))))
            return nil
        }
        guard id == selectedID, let saved = try? store.load(providerInstanceID: id), saved.password == request.password else {
            return refuse(.credentialPersistenceFailed)
        }
        guard let known = readServerIdentity(id) else { return refuse(.localPersistenceFailed) }
        let identity: String
        do { identity = known.isEmpty ? try store.serverIdentity(providerInstanceID: id) : known }
        catch { return refuse(.credentialPersistenceFailed) }
        return connector.connectAgain(request, savedIdentity: identity, completion: completion)
    }

    func submitDemo(_ request: DulcetAccountConnectRequest) {
        guard pendingConnection == nil, accountRemovalStatus == .idle else { return }
        keepAccountBehindForm()
        switchingToServerID = nil
        addingServer = providerInstanceID != nil
        passwordBeforeDemo = passwordFrom
        passwordFrom = nil
        submit(request)
    }

    /// A form that was begun goes with the page, also one a server refused, and the account here is what it was before.
    public func accountPageClosed() {
        accountBehindForm?.pageIsClosed = true
        // A sign-in under way goes on. If it fails, the page comes back and says so. One that is only tried again by itself ends here.
        guard let account = accountBehindForm, currentSnapshot.accountConnection != .connecting || reconnectRetryRunsQuietly,
              pendingConnection == nil, accountRemovalStatus == .idle else { return }
        returnToOpenAccount(account)
        // A Mac's window went to the account page with its Settings window.
        if currentSnapshot.selectedDestination == .settings, account.place != .settings { send(.selectDestination(account.place)) }
    }

    private func returnToOpenAccount(_ account: AccountBehindForm) {
        generation += 1
        let operation = activeOperation
        activeOperation = nil
        operation?.cancel()
        reconnectWillRepeat = false
        accountBehindForm = nil
        addingServer = false
        switchingToServerID = nil
        pendingHTTP = nil
        passwordFrom = account.passwordFrom
        savedReconnectEnabled = account.reconnects
        cancelReconnectRetry()
        cancelLocalNetworkWatch()
        publishInPlace(status: account.status, form: account.form)
        endDroppedKeys()
        requestSavedReconnect(quietly: true)
    }

    /// Before the account page's form stops being the one of the account that is open here.
    private func keepAccountBehindForm() {
        guard accountBehindForm == nil, let savedServerName else { return }
        // A reconnect under way ends with the change.
        let status = currentSnapshot.accountConnection == .connecting ? .saved(serverName: savedServerName) : currentSnapshot.accountConnection
        accountBehindForm = .init(form: currentSnapshot.accountForm, status: status, passwordFrom: passwordFrom, reconnects: savedReconnectEnabled,
                                  place: currentSnapshot.selectedDestination)
    }

    /// Leaves the saved account's own form for a new one beside it.
    private func leaveSavedAccountForm() {
        pendingHTTP = nil
        keepAccountBehindForm()
        cancelActiveSubmission()
        passwordFrom = nil
        // This form is a new draft beside the saved account. Its first keystroke must not
        // resume or publish that account's saved/reconnect state and move focus to Reconnect.
        savedReconnectEnabled = false
        cancelReconnectRetry()
        cancelLocalNetworkWatch()
    }

    public func selectSavedServer(_ id: String) {
        guard accountRemovalStatus == .idle, pendingConnection == nil,
              let store = credentialStore as? any DulcetSavedServerCredentialStoring else { return }
        let record = savedRecord(id, in: store)
        guard let request = record.request else { return }
        if case .missing = record {
            // Only the password is needed; signing in keeps this account's downloads and lists.
            return willTry(.init(request, savedID: id))
        }
        if id == providerInstanceID, currentSnapshot.accountConnection.isConnected { return }
        keepAccountBehindForm()
        addingServer = false
        switchingToServerID = id
        // The first letter typed after a refusal would bring the open account's state back, and take the cursor away.
        if !formIsOpenAccounts { savedReconnectEnabled = false }
        passwordFrom = id
        prepareSavedServerRoutes?(id)
        submit(request)
    }

    private func activateSavedServerOffline(after failure: DulcetAccountFailurePresentation) -> Bool {
        guard let id = switchingToServerID,
              let multi = credentialStore as? any DulcetSavedServerCredentialStoring,
              let saved = try? multi.load(providerInstanceID: id) else { return false }
        do {
            try multi.activate(providerInstanceID: id)
            prepareSavedServerRoutes?(id)
            playbackController?.disconnect()
            providerInstanceID = id
            switchingToServerID = nil
            addingServer = false
            accountBehindForm = nil
            savedReconnectEnabled = true
            savedServerName = Self.savedServerName(for: saved.serverURL)
            restorationTrackIDs = []
            forgetDownloadMarks()
            clearSwitchedAccountTransientState()
            let account = DulcetPlaybackAccount(providerInstanceID: id, normalizedServerURL: saved.serverURL,
                username: saved.username, password: saved.password, allowLocalHTTP: saved.allowLocalHTTP,
                credentialGeneration: multi.credentialGeneration)
            downloadController?.configure(account: account)
            playbackController?.configureOffline(account: account)
            downloadController?.setAutomaticDownloadContactPermitted(false)
            librarySession?.open(account: Self.readerAccount(request: saved,
                normalizedServerURL: saved.serverURL, providerInstanceID: id), mode: .deviceOnly)
            publish(state: .libraryBrowse, destination: .listenNow, form: saved, status: .failed(failure))
            restoreQueueFromCommittedLibrary(providerInstanceID: id)
            retrySavedReconnect(after: failure)
            return true
        } catch { return false }
    }

    public var signOutAccountID: String? { providerInstanceID }

    private var passwordBeforeDemo: String?
    private var formAfterDemo: DulcetAccountConnectRequest?

    public func leaveDemo(opening form: DulcetAccountConnectRequest?) {
        guard accountRemovalStatus == .idle, pendingConnection == nil else { return }
        if let id = providerInstanceID, let store = credentialStore as? any DulcetSavedServerCredentialStoring,
           let saved = savedRecord(id, in: store).request,
           DulcetDemoMusic.isGuest(serverURL: saved.serverURL, username: saved.username) {
            guard hasRemovableAccount else { return }
            formAfterDemo = form
            signOut(discarding: nil) { _ in }
        } else if currentSnapshot.accountConnection == .connecting,
                  DulcetDemoMusic.isGuest(serverURL: currentSnapshot.accountForm.serverURL, username: currentSnapshot.accountForm.username),
                  let previous = preSubmissionSnapshot {
            cancelActiveSubmission()
            addingServer = false
            passwordFrom = passwordBeforeDemo
            if accountBehindForm?.form == previous.accountForm { accountBehindForm = nil }
            currentSnapshot = previous
            snapshotHandler?(previous)
        }
    }

    public func signOut(discarding count: Int64?, askAgain: @escaping @MainActor (Int64?) -> Void) {
        guard accountRemovalStatus != .removing, pendingConnection == nil else { return }
        // It was confirmed for the account that is open here, also if another form was begun while its changes were counted.
        if !formIsOpenAccounts, let account = accountBehindForm { returnToOpenAccount(account) }
        savedReconnectEnabled = false
        cancelReconnectRetry()
        removeAccount(discarding: count, askAgain: askAgain)
    }

    public func pendingAccountChangeCount() -> Int64? {
        guard let providerInstanceID, let countAccountPendingChanges else { return 0 }
        return countAccountPendingChanges(providerInstanceID)
    }

    private func askAboutReplacementChanges(_ count: Int64?) {
        replacementPendingCountSeen = count
        replacementOfferSequence += 1
        let canSend = replacementAllowsSending && librarySession?.reader != nil
            && librarySession?.account?.providerInstanceID == questionedServerID && librarySession?.isOnline == true
        pendingReplacementChanges = DulcetSignOutOffer(
            id: replacementOfferSequence, pendingCount: count, phase: .asking(online: canSend))
    }

    public func confirmServerReplacement() {
        guard pendingConnection != nil, replacementGeneration == generation, accountRemovalStatus == .idle,
              pendingReplacementChanges?.phase != .sending, let retiringID = questionedServerID else { return }
        // An immediately available count can spare the person an interruption to playback.
        if let seen = replacementPendingCountSeen, let countAccountPendingChanges {
            let latest = countAccountPendingChanges(retiringID)
            if latest.map({ $0 > seen }) ?? true {
                askAboutReplacementChanges(latest)
                publishInPlace(status: currentSnapshot.accountConnection, form: currentSnapshot.accountForm)
                return
            }
        }
        executeConfirmedServerReplacement()
    }

    public func retryFailedReplacement() -> Bool {
        guard accountRemovalStatus == .failed, pendingConnection != nil else { return false }
        executeConfirmedServerReplacement()
        return true
    }

    private func executeConfirmedServerReplacement() {
        guard let commit = pendingConnection, let retiringID = questionedServerID,
              replacementGeneration == generation, accountRemovalStatus != .removing else { return }
        pendingReplacementChanges = nil
        if let previous = preSubmissionSnapshot { currentSnapshot = previous }
        addingServer = false
        switchingToServerID = nil
        cancelReconnectRetry()
        do {
            finishStaging = try stageConnection?()
        } catch {
            accountRemovalStatus = .failed
            publishAccountRemovalState(state: .accountRemovalError, status: currentSnapshot.accountConnection)
            return
        }
        removeAccount(replacing: retiringID, discarding: replacementPendingCountSeen, askAgain: { [weak self] latest in
            guard let self, self.replacementGeneration == self.generation else { return }
            self.preSubmissionSnapshot = self.currentSnapshot
            self.askAboutReplacementChanges(latest)
            self.publishInPlace(status: self.currentSnapshot.accountConnection, form: self.currentSnapshot.accountForm)
        }, afterRemoval: { [weak self] in
            guard let self else { return }
            self.clearReplacementQuestion()
            commit()
        })
    }

    private func clearReplacementQuestion() {
        stageConnection = nil
        pendingConnection = nil
        questionedServerID = nil
        replacementDownloadCount = nil
        pendingReplacementChanges = nil
        replacementPendingCountSeen = 0
        replacementAllowsSending = false
    }

    public func answerPlainHTTPOffer(connect: Bool) {
        guard let offer = pendingHTTP else { return }
        pendingHTTP = nil
        guard connect else {
            publishInPlace(status: currentSnapshot.accountConnection, form: currentSnapshot.accountForm)
            if accountBehindForm?.pageIsClosed == true { accountPageClosed() }
            return
        }
        passwordFrom = offer.passwordFrom
        submit(offer.request, inPlace: offer.inPlace)
    }

    public func sendChangesThenConfirmReplacement() {
        guard pendingConnection != nil, generation == replacementGeneration, replacementAllowsSending,
              let offer = pendingReplacementChanges, offer.phase != .sending,
              let session = librarySession,
              session.reader != nil,
              session.account?.providerInstanceID == questionedServerID else { return }
        let sendGeneration = generation
        let reader = session.readerGeneration
        replacementOfferSequence += 1
        let attempt = replacementOfferSequence
        pendingReplacementChanges = DulcetSignOutOffer(
            id: replacementOfferSequence,
            pendingCount: offer.pendingCount,
            phase: .sending
        )
        publishInPlace(status: currentSnapshot.accountConnection, form: currentSnapshot.accountForm)
        session.submitPendingChanges { [weak self] reached in
            guard let self, self.generation == sendGeneration,
                  session.readerGeneration == reader, session.account?.providerInstanceID == self.questionedServerID,
                  self.pendingReplacementChanges?.id == attempt else { return }
            session.pendingChangeCount { [weak self] pending in
                guard let self, self.generation == sendGeneration,
                      session.readerGeneration == reader, session.account?.providerInstanceID == self.questionedServerID,
                      self.pendingReplacementChanges?.id == attempt else { return }
                if reached, pending.count == 0 {
                    self.replacementPendingCountSeen = 0
                    self.executeConfirmedServerReplacement()
                } else {
                    self.replacementPendingCountSeen = pending.count
                    self.replacementOfferSequence += 1
                    self.pendingReplacementChanges = DulcetSignOutOffer(
                        id: self.replacementOfferSequence,
                        pendingCount: pending.count,
                        phase: reached ? .asking(online: true) : .sendFailed
                    )
                    self.publishInPlace(status: self.currentSnapshot.accountConnection, form: self.currentSnapshot.accountForm)
                }
            }
        }
    }

    public func cancelServerReplacement() {
        guard pendingConnection != nil, accountRemovalStatus == .idle else { return }
        if let questionedServerID { libraryQuestionAnswered(questionedServerID) }
        clearReplacementQuestion()
        switchingToServerID = nil
        addingServer = false
        generation += 1
        if let previous = preSubmissionSnapshot {
            currentSnapshot = previous
            snapshotHandler?(previous)
        } else { publishSavedAccountOrIdle(form: currentSnapshot.accountForm) }
        endDroppedKeys()
        if accountBehindForm?.pageIsClosed == true { accountPageClosed() }
    }

    /// Authentication completes before choosing an owner. Typed spelling cannot override a
    /// server-confirmed canonical principal, and a different saved server never reuses its UUID.
    private func acceptConnectedAccount(_ account: DulcetConnectedAccountSummary,
        request: DulcetAccountConnectRequest, proof: SavedAuthentication?, libraryChecked: Bool = false,
        failed: @escaping @MainActor (DulcetAccountFailurePresentation) -> Void,
        completion: @escaping @MainActor (DulcetAccountConnectRequest) -> Void) {
        let saved = request.savingConnectedAccount(account)
        let multi = credentialStore as? any DulcetSavedServerCredentialStoring
        let originalID = providerInstanceID
        let originalRequest = try? credentialStore?.load()
        var targetID: String?
        if !addingServer, originalRequest == saved { targetID = originalID }
        if targetID == nil, let multi {
            targetID = multi.savedProviderInstanceIDs.first { id in
                guard let old = savedRecord(id, in: multi).request
                    ?? readSavedPrincipal(id).map(Self.requestWithoutPassword) else { return false }
                return identityPolicy.samePrincipal(old.serverURL, old.username, saved.serverURL, saved.username)
            }
        }
        if targetID == nil { targetID = selectedID }
        // Exact saved-credential proof may establish a server-confirmed canonical alias.
        let aliasProof = proof.map {
            $0.providerInstanceID == targetID && $0.request.username == request.username && $0.request.password == request.password &&
            identityPolicy.samePrincipal($0.request.serverURL, saved.username, saved.serverURL, saved.username)
        } ?? false
        let record = targetID.flatMap { id in multi.map { savedRecord(id, in: $0) } }
        if case .unreadable = record {
            failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .credentialPersistenceFailed, serverName: account.serverName)))
            return
        }
        let old = record?.request ?? (targetID == originalID ? originalRequest : nil)
        let oldIdentity: String
        if let targetID {
            guard let persisted = readServerIdentity(targetID) else {
                failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .localPersistenceFailed, serverName: account.serverName)))
                return
            }
            oldIdentity = persisted.isEmpty ? ((try? multi?.serverIdentity(providerInstanceID: targetID)) ?? "") : persisted
        } else { oldIdentity = "" }
        let replacement = identityPolicy.isReplacement(oldIdentity, account.serverIdentity)
        let samePrincipal = old.map { identityPolicy.samePrincipal($0.serverURL, $0.username, saved.serverURL, saved.username) } ?? true
        if replacement, samePrincipal || aliasProof, !libraryChecked, let checkLibrary, let targetID {
            let checkedGeneration = generation
            var answered = false
            let operation = checkLibrary(targetID, oldIdentity, account.serverIdentity, saved) { [weak self] outcome in
                answered = true
                guard let self, self.generation == checkedGeneration else { return }
                self.activeOperation = nil
                if case let .failed(failure) = outcome {
                    self.reconnectWillRepeat = failure.kind != .transportCancelled && failure.automaticRetryFloor != nil
                    failed(failure)
                } else {
                    // After the same library was accepted, this no longer finds a replacement.
                    self.acceptConnectedAccount(account, request: request, proof: proof, libraryChecked: true,
                        failed: failed, completion: completion)
                }
            }
            if !answered, generation == checkedGeneration { activeOperation = operation }
            return
        }
        if replacement, targetID == originalID { quarantineServerIdentity() }
        let destructive = old != nil && (replacement || (!samePrincipal && !aliasProof))
        let instanceID = destructive || targetID == nil ? providerInstanceIDFactory() : targetID!
        let retiringID = destructive ? targetID : nil
        let acceptedGeneration = generation
        let commit: @MainActor () -> Void = { [weak self] in
            guard let self, self.generation == acceptedGeneration else { return }
            var failureKind: DulcetAccountFailureKind = .localPersistenceFailed
            do {
                if !destructive, instanceID == originalID {
                    try self.prepareMediaOwnership(proof, account: account, request: saved, instanceID: instanceID)
                }
                failureKind = .credentialPersistenceFailed
                if !destructive {
                    if let multi {
                        try multi.save(saved, providerInstanceID: instanceID, serverIdentity: account.serverIdentity)
                    } else if let scoped = self.credentialStore as? any DulcetProviderInstanceCredentialStoring {
                        try scoped.save(saved, providerInstanceID: instanceID)
                    } else { try self.credentialStore?.save(saved) }
                }
                failureKind = .localPersistenceFailed
                if originalID != instanceID {
                    self.playbackController?.disconnect()
                    self.clearSwitchedAccountTransientState()
                } else {
                    self.libraryAlbums = []
                }
                if !self.formIsOpenAccounts { self.savedReconnectEnabled = true }
                self.providerInstanceID = instanceID
                if self.passwordFrom != instanceID { self.passwordFrom = nil }
                self.endProtectedDataWait()
                self.addingServer = false
                self.accountBehindForm = nil
                self.switchingToServerID = nil
                self.restorationTrackIDs = []
                self.forgetDownloadMarks()
                if self.credentialStore != nil { self.savedServerName = account.serverName }
                guard self.acceptServerIdentity(instanceID, account.serverIdentity) else { throw SavedAuthenticationFailure.superseded }
                // Playback can synchronously request system artwork here. Its authenticated
                // reader and Connected snapshot become available in this same main-actor turn.
                self.installingAuthenticatedAccount = true
                defer { self.installingAuthenticatedAccount = false }
                self.configurePlayback(account: account, request: saved)
                self.openConnectedReader(account: account, request: saved)
                completion(saved)
                self.endDroppedKeys()
            } catch {
                if destructive {
                    // The replacement is already saved. Keep it for the next reconnect.
                    self.endDroppedKeys()
                    self.reopenOffline()
                    self.publishInPlace(status: .failed(DulcetAccountErrorPresenter.presentation(for:
                        DulcetAccountErrorContext(kind: failureKind, serverName: account.serverName))), form: saved)
                    return
                }
                self.endDroppedKeys()
                failed(DulcetAccountErrorPresenter.presentation(for:
                    .init(kind: error is DulcetCredentialStoreError ? .credentialPersistenceFailed : failureKind, serverName: account.serverName)))
            }
        }
        if destructive, let retiringID {
            let count: Int?
            if let countAccountDownloads { count = countAccountDownloads(retiringID) }
            else if let downloadController { count = downloadController.downloadCountToRemove }
            else { count = 0 }
            guard let count else {
                failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .localPersistenceFailed, serverName: account.serverName)))
                return
            }
            func presentReplacementQuestion(_ pendingChanges: Int64?) {
                if let originalRequest {
                    preSubmissionSnapshot?.accountForm = originalRequest
                    passwordFrom = originalID
                }
                replacementGeneration = acceptedGeneration
                replacementDownloadCount = count
                stageConnection = { [credentialStore] in
                    try credentialStore?.stageReplacement(saved, id: instanceID, serverIdentity: account.serverIdentity,
                                                          replacing: retiringID)
                }
                pendingConnection = commit
                questionedServerID = retiringID
                replacementAllowsSending = !replacement
                replacementPendingCountSeen = pendingChanges
                if pendingChanges == nil || (pendingChanges ?? 0) > 0 {
                    askAboutReplacementChanges(pendingChanges)
                } else {
                    pendingReplacementChanges = nil
                }
                // The question is global chrome, including an automatic reconnect from Library.
                publishInPlace(status: .saved(serverName: savedServerName ?? account.serverName), form: request)
            }
            if let session = librarySession, session.reader != nil,
               session.account?.providerInstanceID == retiringID {
                let reader = session.readerGeneration
                session.pendingChangeCount { [weak self] pending in
                    guard let self, self.generation == acceptedGeneration, session.readerGeneration == reader,
                          session.account?.providerInstanceID == retiringID else { return }
                    presentReplacementQuestion(pending.count)
                }
            } else if let countAccountPendingChanges {
                presentReplacementQuestion(countAccountPendingChanges(retiringID))
            } else {
                presentReplacementQuestion(0)
            }
        } else { commit() }
    }

    /// Connects with `request`. `inPlace` is a saved-account launch, a lifecycle retry, or a
    /// local-network grant: it
    /// never moves them, wherever they go before it lands: the account status says it is
    /// connecting (Connection shows that, with Cancel, if they go there), and the outcome is
    /// recorded on whatever surface they are on. That is decided here, when the retry is made,
    /// and not re-decided from where the person happens to be when it completes.
    private func submit(
        _ request: DulcetAccountConnectRequest,
        inPlace: Bool = false,
        automatic: Bool = false,
        quiet: Bool = false
    ) {
        guard accountRemovalStatus != .removing, pendingConnection == nil else { return }
        pendingHTTP = nil
        let originID = passwordFrom
        // Capture before publishing the submitted form or invoking a synchronous connector.
        // Only these exact saved credentials can establish continuity with their media owner.
        preSubmissionSnapshot = currentSnapshot
        accountBehindForm?.pageIsClosed = false
        tries(request)
        let savedAuthentication = savedAuthentication(for: request)
        cancelLibraryBrowse()
        cancelLibraryRefresh()
        // Whatever is held describes the connection being replaced, so it stops being an answer
        // even if this submission is for the same server.
        libraryReadCompleted = false
        // Where the person was when they asked to connect. Reconnect is reachable from the library
        // surface now, and sending them to settings on success answers a request they did not make:
        // they pressed Reconnect on the library screen to see their library.
        let origin = currentSnapshot.selectedDestination
        cancelLocalNetworkWatch()
        generation += 1
        let submissionGeneration = generation
        let supersededOperation = activeOperation
        activeOperation = nil
        supersededOperation?.cancel()
        reconnectRetryRunsQuietly = quiet
        if inPlace {
            // The refusal it answers no longer applies; the status says what is happening now.
            publishInPlace(status: .connecting, form: quiet ? currentSnapshot.accountForm : request)
        } else {
            publish(state: .accountConnecting, form: request, status: .connecting)
        }

        var answered = false
        let operation = connects(request, from: originID) { [weak self] outcome in
            answered = true
            guard let self, self.generation == submissionGeneration else { return }
            self.activeOperation = nil
            self.reconnectWillRepeat = if case let .failed(failure) = outcome {
                failure.kind != .transportCancelled && failure.automaticRetryFloor != nil
            } else { false }
            if case let .failed(failure) = outcome, request.holdsDeviceKey, failure.kind == .invalidCredentials || failure.kind == .deviceRemoved {
                self.keyEnded(failure, request: request, inPlace: inPlace)
                return
            }
            if case let .failed(failure) = outcome, request.holdsDeviceKey, failure.kind.family != .transport, !self.reconnectWillRepeat { self.endDroppedKeys() }
            if case let .failed(failure) = outcome, let address = failure.plainHTTPAddress {
                let plain = DulcetAccountConnectRequest(serverURL: address, username: request.username,
                                                        password: request.password, allowLocalHTTP: true)
                self.pendingHTTP = (plain, originID, inPlace)
                let status = self.savedServerName.map { DulcetAccountConnectionStatus.saved(serverName: $0) } ?? .idle
                self.publishInPlace(status: self.addingServer ? .idle : status, form: request)
                return
            }
            if inPlace {
                self.completeInPlace(outcome, request: request, automatic: automatic,
                    savedAuthentication: savedAuthentication)
                return
            }
            switch outcome {
            case let .connected(account):
                self.acceptConnectedAccount(account, request: request, proof: savedAuthentication, failed: { [weak self] failure in
                    guard let self else { return }
                    self.publish(state: failure.kind.family.presentationState, destination: .settings, form: request,
                        status: .failed(failure))
                    self.retrySavedReconnect(after: failure)
                }) { [weak self] saved in
                    guard let self else { return }
                    self.publish(state: .accountConnected, destination: .settings, form: saved, status: .connected(account))
                    if origin == .library || origin == .listenNow || origin == .settings {
                        if self.readerOwnsLibrary {
                            self.publish(state: .libraryBrowse, destination: origin == .settings ? .listenNow : origin,
                                         form: saved, status: .connected(account))
                        } else { self.openLibrary(reason: .connected) }
                    }
                }
            case let .failed(failure) where self.switchingToServerID != nil && self.passwordFrom != nil &&
                (failure.kind == .transportUnreachable || failure.kind == .transportTimeout):
                if !self.activateSavedServerOffline(after: failure) {
                    self.publish(state: failure.kind.family.presentationState, form: request, status: .failed(failure))
                }
            case let .failed(failure) where failure.kind == .transportCancelled:
                self.publishSavedAccountOrIdle(form: request)
            case let .failed(failure) where self.localNetworkAccess != nil
                && (failure.kind == .transportUnreachable || failure.kind == .transportTimeout):
                // An unreachable local server may only be unreachable because the system has not
                // been given -- or has not yet been asked for -- local-network access. Ask the
                // system before blaming the server; the spinner stays up while it answers.
                self.resolveLocalNetworkAccess(
                    after: failure,
                    request: request,
                    generation: submissionGeneration
                )
            case let .failed(failure):
                self.publish(
                    state: failure.kind.family.presentationState,
                    destination: .settings,
                    form: self.openForPassword(request, after: failure),
                    status: .failed(failure)
                )
                self.retrySavedReconnect(after: failure)
            }
        }
        if !answered, generation == submissionGeneration,
           inPlace || currentSnapshot.state == .accountConnecting {
            activeOperation = operation
        }
    }

    /// Hears of every device key that nobody holds any more: one that wasn't kept, and one that another took the place of. It would stand
    /// in the list of devices, and work, all the same.
    public var onKeyDropped: (@MainActor (DulcetAccountConnectRequest) -> Void)?
    /// Keys that were saved or tried here and haven't been ended.
    private var knownKeys: [DulcetAccountConnectRequest] = []

    /// Nil when what is saved can't be read: then nothing is known to be nobody's.
    private func savedKeys() -> [DulcetAccountConnectRequest]? {
        // One whose sign-in is gone from the Keychain holds no key; the others still hold theirs.
        func held(_ load: () throws -> DulcetAccountConnectRequest?) throws -> DulcetAccountConnectRequest? {
            do { return try load() } catch DulcetCredentialStoreError.credentialMissing { return nil }
        }
        do {
            var saved = [try held { try credentialStore?.load() }]
            if let multi = credentialStore as? any DulcetSavedServerCredentialStoring {
                for id in multi.savedProviderInstanceIDs { saved.append(try held { try multi.load(providerInstanceID: id) }) }
            }
            return saved.compactMap { $0 }.filter(\.holdsDeviceKey)
        } catch { return nil }
    }
    private func remember(_ key: DulcetAccountConnectRequest) {
        if key.holdsDeviceKey, !knownKeys.contains(where: { $0.password == key.password }) { knownKeys.append(key) }
    }
    private func tries(_ request: DulcetAccountConnectRequest) {
        ((savedKeys() ?? []) + [request]).forEach(remember)
        endDroppedKeys(except: request)
    }
    private func endDroppedKeys(except trying: DulcetAccountConnectRequest? = nil) {
        guard !knownKeys.isEmpty, let saved = savedKeys() else { return }
        // One that is kept ends where it is saved, whichever address it came from.
        knownKeys = knownKeys.map { key in saved.first { $0.password == key.password } ?? key }
        let dropped = knownKeys.filter { key in key.password != trying?.password && !saved.contains { $0.password == key.password } }
        knownKeys.removeAll(where: dropped.contains)
        dropped.forEach { onKeyDropped?($0) }
    }

    /// This device's own key is no good any more, and nothing brings it back: it isn't tried again, and the password field is left to
    /// the person. The account and the music stay until somebody signs out here, also when the server says that this device was removed:
    /// whoever read a key on an open network could make it say that.
    private func keyEnded(_ failure: DulcetAccountFailurePresentation, request: DulcetAccountConnectRequest, inPlace: Bool) {
        cancelReconnectRetry()
        let form = DulcetAccountConnectRequest(serverURL: request.serverURL, username: request.username, password: "", allowLocalHTTP: request.allowLocalHTTP)
        passwordFrom = nil
        let words = failure.kind == .deviceRemoved ? failure : DulcetAccountErrorPresenter.presentation(for: .init(
            kind: .invalidCredentials, serverName: failure.serverName, hasOwnKey: true))
        if switchingToServerID == providerInstanceID { switchingToServerID = nil }
        if selectedID == providerInstanceID, savedForForm == request { savedReconnectEnabled = false }
        if inPlace { publishInPlace(status: .failed(words), form: form) }
        else { publish(state: words.kind.family.presentationState, destination: .settings, form: form, status: .failed(words)) }
        endDroppedKeys()
    }

    /// The outcome of a connection made in place, recorded where the person is. Success opens
    /// the library or search they are looking at with the new connection; a failure is kept on
    /// the account status, which Settings shows the next time they go there -- or at once, when
    /// that is where they are.
    private func completeInPlace(
        _ outcome: DulcetAccountConnectOutcome,
        request: DulcetAccountConnectRequest,
        automatic: Bool,
        savedAuthentication: SavedAuthentication?
    ) {
        switch outcome {
        case let .connected(account):
            acceptConnectedAccount(account, request: request, proof: savedAuthentication, failed: { [weak self] failure in
                guard let self else { return }
                self.publishInPlace(status: self.reconnectFailureStatus(failure, automatic: automatic), form: request)
                self.retrySavedReconnect(after: failure)
            }) { [weak self] saved in
                guard let self else { return }
                self.reconnectRetryDelay = .seconds(2)
                self.cancelReconnectRetry()
                self.publishInPlace(status: .connected(account), form: saved)
                switch self.currentSnapshot.selectedDestination {
                case .library, .browse: self.openLibrary(reason: .connected)
                case .search: self.openSearch()
                case .listenNow, .radio, .nowPlaying, .settings: break
                }
            }
        case let .failed(failure) where failure.kind == .transportCancelled:
            publishInPlace(status: .saved(serverName: savedServerName ?? ""), form: request)
        case let .failed(failure) where localNetworkAccess != nil && !localNetworkRetryUsed
            && (failure.kind == .transportUnreachable || failure.kind == .transportTimeout):
            resolveLocalNetworkAccess(after: failure, request: request, generation: generation, automatic: automatic)
        case let .failed(failure):
            publishInPlace(status: reconnectFailureStatus(failure, automatic: automatic), form: openForPassword(request, after: failure))
            retrySavedReconnect(after: failure)
        }
    }

    /// An automatic transient failure leaves the saved account's one offline presentation.
    /// The retry keeps the failure's timing policy; manual and terminal failures keep their words.
    private func reconnectFailureStatus(
        _ failure: DulcetAccountFailurePresentation,
        automatic: Bool
    ) -> DulcetAccountConnectionStatus {
        reconnectWillRepeat = failure.automaticRetryFloor != nil
        if automatic, failure.automaticRetryFloor != nil, let savedServerName {
            return .saved(serverName: savedServerName)
        }
        return .failed(failure)
    }

    /// Republishes the surface that is showing with a new account status, moving nothing. On
    /// Settings the state is the status's own, so Connection shows what the status says.
    private func publishInPlace(
        status: DulcetAccountConnectionStatus,
        form: DulcetAccountConnectRequest
    ) {
        publish(
            state: currentSnapshot.selectedDestination == .settings
                ? status.accountPresentationState
                : currentSnapshot.state,
            destination: currentSnapshot.selectedDestination,
            form: form,
            status: status,
            musicFolders: currentSnapshot.musicFolders,
            artists: currentSnapshot.artists,
            albums: currentSnapshot.albums,
            selectedAlbum: currentSnapshot.selectedAlbum,
            selectedArtist: currentSnapshot.selectedArtist,
            libraryFailure: currentSnapshot.libraryFailure,
            selectedAlbumTracksFailure: currentSnapshot.selectedAlbumTracksFailure
        )
    }

    private func resolveLocalNetworkAccess(
        after failure: DulcetAccountFailurePresentation,
        request: DulcetAccountConnectRequest,
        generation submissionGeneration: Int,
        automatic: Bool = false
    ) {
        guard let localNetworkAccess else { return }
        var answered = false
        let watchID = UUID()
        localNetworkWatchID = watchID
        localNetworkWatch = localNetworkAccess.watch(serverURL: request.serverURL) { [weak self] access in
            guard let self,
                  self.generation == submissionGeneration,
                  self.localNetworkWatchID == watchID else { return }
            defer { answered = true }
            switch access {
            case .denied:
                self.localNetworkRefusedRequest = request
                self.publishLocalNetworkAnswer(
                    DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(
                        kind: .localNetworkAccessDenied,
                        serverName: failure.serverName
                    )),
                    request: request,
                    automatic: automatic
                )
            case .notDenied where !answered:
                // Privacy was never the obstacle: the original failure stands.
                self.endLocalNetworkWatch()
                self.publishLocalNetworkAnswer(failure, request: request, automatic: automatic)
                self.retrySavedReconnect(after: failure)
            case .notDenied:
                // Access was granted after it blocked the connection, so retry it once, as the
                // person would have to. This watch is still live, so the refusal it reported
                // still stands: anything that ends it -- another connection, Cancel, removing
                // the account, editing what the refused connection would send -- cancels the
                // watch. What the status shows is not asked, because opening a saved account's
                // library replaces the refusal there with "saved", and that person is waiting
                // for this connection.
                // Visibly only while they are still on the explanation: someone who has gone to
                // Library or Search in the meantime is connected where they are, not taken back
                // to the Connection screen to watch a spinner.
                self.endLocalNetworkWatch()
                guard !self.localNetworkRetryUsed else { return }
                self.localNetworkRetryUsed = true
                self.submit(
                    request,
                    inPlace: automatic || (self.currentSnapshot.selectedDestination != .settings && self.accountBehindForm == nil),
                    automatic: automatic
                )
            }
        }
    }

    /// An answer from the privacy check, recorded where the person is. The spinner was waiting
    /// on it, and it can take as long as the person takes to answer the system's prompt, so
    /// someone who has gone to Library or Search meanwhile is not taken back to Connection:
    /// Connection shows it when they come to it. Another sign-in than the saved one says how it ended, also to whoever closed its page.
    private func publishLocalNetworkAnswer(
        _ answer: DulcetAccountFailurePresentation,
        request: DulcetAccountConnectRequest,
        automatic: Bool = false
    ) {
        let status = reconnectFailureStatus(answer, automatic: automatic)
        guard currentSnapshot.selectedDestination == .settings || accountBehindForm != nil else {
            publishInPlace(status: status, form: request)
            return
        }
        publish(
            state: status.accountPresentationState,
            destination: .settings,
            form: request,
            status: status
        )
    }

    /// Editing what the refused connection would send -- the address above all, but any field
    /// the retry would send and then write back into the form -- ends the refusal. The
    /// automatic retry would otherwise connect with the old values and replace the edit with
    /// them. The account status stops promising a connection that will no longer be made, and
    /// the edit is kept.
    private func accountFormEdited(_ edit: DulcetAccountConnectRequest) {
        if pendingConnection != nil { return }
        let previous = currentSnapshot.accountForm
        let clearPassword = passwordFrom != nil && edit.username != previous.username && edit.password == previous.password
        let form = clearPassword
            ? DulcetAccountConnectRequest(serverURL: edit.serverURL, username: edit.username, password: "", allowLocalHTTP: edit.allowLocalHTTP)
            : edit
        if form != previous { keepAccountBehindForm() }
        // Navigation and unrelated source updates publish this snapshot again. Keep the
        // draft there even when an ordinary keystroke needs no publication of its own.
        defer { currentSnapshot.accountForm = form }
        if clearPassword || form.password != previous.password { passwordFrom = nil }
        let dismissOffer = pendingHTTP != nil && form != previous
        if dismissOffer { pendingHTTP = nil }
        if savedReconnectEnabled || currentSnapshot.accountConnection == .connecting,
           !currentSnapshot.accountConnection.isConnected, form != previous {
            // Editing a saved account starts a draft. No automatic completion may overwrite it.
            savedReconnectEnabled = false
            cancelReconnectRetry()
            cancelLocalNetworkWatch()
            generation += 1
            let operation = activeOperation
            activeOperation = nil
            operation?.cancel()
            // A refused sign-in stays refused until the server has been asked again, and another server stays another one.
            publishInPlace(status: formIsRefused || savedAddressHasAnotherServer ? currentSnapshot.accountConnection : savedServerName.map { .saved(serverName: $0) } ?? .idle, form: form)
            return
        }
        if dismissOffer || clearPassword { publishInPlace(status: currentSnapshot.accountConnection, form: form) }
        guard let refused = localNetworkRefusedRequest, form != refused else { return }
        cancelLocalNetworkWatch()
        publishInPlace(status: savedServerName.map { .saved(serverName: $0) } ?? .idle, form: form)
    }

    private func endLocalNetworkWatch() {
        localNetworkWatch = nil
        localNetworkWatchID = nil
        localNetworkRefusedRequest = nil
    }

    private func cancelLocalNetworkWatch() {
        localNetworkWatch?.cancel()
        endLocalNetworkWatch()
    }

    private func publish(
        state: DulcetPresentationState,
        destination: DulcetSidebarDestination = .settings,
        form: DulcetAccountConnectRequest,
        status: DulcetAccountConnectionStatus,
        musicFolders: [DulcetMusicFolder] = [],
        artists: [DulcetArtist] = [],
        albums: [DulcetAlbum] = [],
        selectedAlbum: DulcetAlbum? = nil,
        selectedArtist: DulcetArtist? = nil,
        libraryFailure: DulcetLibraryFailure? = nil,
        selectedAlbumTracksFailure: DulcetLibraryFailure? = nil
    ) {
        currentSnapshot = Self.snapshot(
            state: state,
            destination: destination,
            form: form,
            status: status,
            musicFolders: musicFolders,
            artists: artists,
            albums: albums,
            selectedAlbum: selectedAlbum,
            selectedArtist: selectedArtist,
            libraryFailure: libraryFailure,
            playback: latestPlaybackPresentation,
            selectedAlbumTracksFailure: selectedAlbumTracksFailure,
            searchQuery: searchQuery,
            searchResults: searchResults,
            searchHasMoreKinds: searchHasMoreKinds,
            searchLoadingMoreKind: searchLoadingMoreKind,
            searchFailure: searchFailure,
            accountRemoval: accountRemovalStatus,
            refusedQueueEdits: refusedQueueEdits,
            queueEditConfirmation: queueEditConfirmation
        )
        noteSavedConnection(status)
        snapshotHandler?(currentSnapshot)
    }

    private static func snapshot(
        state: DulcetPresentationState,
        destination: DulcetSidebarDestination = .settings,
        form: DulcetAccountConnectRequest,
        status: DulcetAccountConnectionStatus,
        musicFolders: [DulcetMusicFolder] = [],
        artists: [DulcetArtist] = [],
        albums: [DulcetAlbum] = [],
        selectedAlbum: DulcetAlbum? = nil,
        selectedArtist: DulcetArtist? = nil,
        libraryFailure: DulcetLibraryFailure? = nil,
        playback: DulcetPlaybackPresentation = .unavailable,
        selectedAlbumTracksFailure: DulcetLibraryFailure? = nil,
        searchQuery: String = "",
        searchResults: [DulcetSearchResult] = [],
        searchHasMoreKinds: Set<DulcetSearchResultKind> = [],
        searchLoadingMoreKind: DulcetSearchResultKind? = nil,
        searchFailure: DulcetSearchFailure? = nil,
        accountRemoval: DulcetAccountRemovalStatus = .idle,
        refusedQueueEdits: Int = 0,
        queueEditConfirmation: DulcetQueueEditConfirmation? = nil
    ) -> DulcetSnapshot {
        let connectivity: DulcetConnectivity = switch status {
        case .idle, .connecting:
            .unavailable
        case let .saved(serverName):
            .disconnected(serverName: serverName)
        case let .connected(account):
            .online(serverName: account.serverName)
        case let .failed(failure):
            .connectionFailed(.account(failure))
        }
        return DulcetSnapshot(
            state: state,
            selectedDestination: destination,
            accountConnected: {
                if case .connected = status { return true }
                return false
            }(),
            connectivity: connectivity,
            albums: albums,
            musicFolders: musicFolders,
            artists: artists,
            looseTracks: [],
            recentlyAddedTracks: [],
            selectedAlbum: selectedAlbum,
            selectedArtist: selectedArtist,
            // Only a ready presentation carries a now-playing value into the snapshot: the menu
            // commands and the Now Playing surface both key off its presence.
            nowPlaying: playback.status == .ready ? playback.nowPlaying : nil,
            playbackStatus: playback.status,
            playbackFailure: playback.failure,
            refusedQueueEdits: refusedQueueEdits,
            queueEditConfirmation: queueEditConfirmation,
            playbackSkipNotice: playback.skipNotice,
            searchQuery: searchQuery,
            searchResults: searchResults,
            searchHasMoreKinds: searchHasMoreKinds,
            searchLoadingMoreKind: searchLoadingMoreKind,
            searchFailure: searchFailure,
            captureDate: Date(timeIntervalSince1970: 0),
            accountForm: form,
            accountConnection: status,
            accountRemoval: accountRemoval,
            libraryFailure: libraryFailure,
            selectedAlbumTracksFailure: selectedAlbumTracksFailure
        )
    }

    /// Why the library surface is being opened. Only one of these is a reason to contact the
    /// server again, which is the whole point of naming them: re-entering a screen is not an
    /// event about the library, it is an event about navigation.
    private enum DulcetLibraryOpenReason {
        /// The person navigated to the library, or activated a search result that lives in it.
        /// Whatever is already held is still the answer.
        case entered
        /// A connection was just established. Anything held describes a different session.
        case connected
        /// The refresh cadence elapsed. Reading is what the cadence is for.
        case refresh
    }

    /// The read policy, in one place because the previous behaviour was not a policy — it was the
    /// absence of one, and it re-read the whole library on every tap of the Library button.
    ///
    /// A read happens when there is nothing held (first entry, or the held data was invalidated),
    /// when the previous attempt failed (the error surface's Try Again re-enters), when a
    /// connection is established, and when the cadence elapses. It does NOT happen because
    /// somebody came back to the screen, and it does not happen because somebody re-entered a
    /// screen that is *already reading*. Staleness is already the cadence's job; adding a second,
    /// implicit staleness rule keyed on navigation would mean the library is re-read as often as
    /// the person happens to tab around, which is not a property anyone chose.
    ///
    /// 🚨 **Initiation is guarded here, not just publication.** `libraryGeneration` stops a
    /// superseded read from *publishing*, which is a different question from whether a second read
    /// should have *started*. One open costs a preview walk plus a sync that walks every stage
    /// twice — 57 requests against a 2,498-album / 4,996-track server, measured by execution in
    /// `LibraryFirstPaintCostTest`.
    ///
    /// ⚠️ **The request count is no longer the argument, and the correctness is.** Before the
    /// whole-library enumeration transport landed, the same duplicate open cost about 5,023
    /// requests, and saving those was reason enough on its own. It is now 57, so what this guard
    /// is actually worth is what it was always worth underneath the arithmetic: a read that has
    /// already painted is not thrown away, and the grid the person is looking at is not replaced
    /// by a spinner. Do not re-derive the value of this guard from the request count.
    private func openLibrary(
        reason: DulcetLibraryOpenReason,
        selecting selection: DulcetLibrarySelection? = nil
    ) {
        if readerOwnsLibrary {
            // The reader draws the library and the store owns its pages; nothing is read here.
            cancelLibraryBrowse()
            cancelLibraryRefresh()
            publish(
                state: .libraryBrowse,
                destination: .library,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        if reason == .entered, currentSnapshot.accountConnection.isConnected {
            // Deliberately before the cancels below: the refresh cadence measures time since the
            // last full read and must keep running across navigation, and a read that is still
            // running must not be cancelled by the act of arriving at the screen it is reading for.
            //
            // Held data answers navigation only when it can actually answer it. A search can
            // return an album the last read did not include — the server has it and we simply
            // have not looked since — so an unsatisfiable selection falls through and reads
            // rather than dropping the person on the grid they did not ask for.
            if libraryReadCompleted {
                if let selection {
                    if presentLibrarySelection(selection) { return }
                } else {
                    republishHeldLibrary()
                    return
                }
            } else if activeLibraryOperation != nil,
                      currentSnapshot.selectedDestination == .library {
                // A read is already running, on the screen the person is already on — so this is
                // not a navigation event at all, and the read it would start is the one already in
                // flight. The window is the gap between the preview painting and the sync
                // committing, and `selectDestination(.library)` is this surface's ONLY way back out
                // of an album (see `republishHeldLibrary`), so the person walks into it by using
                // the app normally. Falling through here cancelled that read and began another,
                // which replaced the grid the person was looking at with a spinner.
                //
                // How LONG that window is, is a property of the sync's transport and not of this
                // file: the enumeration walks shortened it by roughly two orders of magnitude in
                // request count. It is narrower than it was, and it is not zero — nothing here may
                // assume a duration, which is why the guard is on the operation being live rather
                // than on any elapsed time.
                //
                // A *selection* is still a real request: it names something the in-flight read was
                // not asked to select and may not carry, so an unsatisfiable one reads, exactly as
                // it does once a read has completed.
                if let selection {
                    if presentLibrarySelection(selection) { return }
                } else {
                    // Leaving an album detail ends interest in its track list, which is what the
                    // cancel below would otherwise have done.
                    cancelAlbumTracks()
                    republishHeldLibrary(whenEmpty: .libraryLoading)
                    return
                }
            }
        }
        cancelLibraryBrowse()
        cancelLibraryRefresh()
        guard case let .connected(account) = currentSnapshot.accountConnection else {
            if let savedServerName,
               let providerInstanceID,
               let committedBrowser = libraryBrowser as? any DulcetCommittedLibraryBrowsing {
                loadCommittedLibrary(
                    from: committedBrowser,
                    providerInstanceID: providerInstanceID,
                    savedServerName: savedServerName,
                    selection: selection
                )
                return
            }
            if let savedServerName {
                publish(
                    state: .accountSavedDisconnected,
                    destination: .library,
                    form: currentSnapshot.accountForm,
                    status: savedAccountStatus(serverName: savedServerName)
                )
                return
            }
            publish(
                state: .emptyLibraryNoAccount,
                destination: .library,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        if let selection, presentLibrarySelection(selection) {
            return
        }
        guard let libraryBrowser else {
            publish(
                state: .emptyLibraryConnected,
                destination: .library,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        let instanceID = providerInstanceID ?? providerInstanceIDFactory()
        providerInstanceID = instanceID
        libraryGeneration += 1
        let requestGeneration = libraryGeneration
        let form = currentSnapshot.accountForm
        // A read that has started has not finished. If it is cancelled — by leaving the screen,
        // reconnecting, or removing the account — re-entering must read again rather than redraw
        // a half-answered library.
        libraryReadCompleted = false
        publish(
            state: .libraryLoading,
            destination: .library,
            form: form,
            status: currentSnapshot.accountConnection
        )
        let operation = libraryBrowser.browse(DulcetLibraryBrowseRequest(
            providerInstanceID: instanceID,
            normalizedServerURL: account.normalizedServerURL,
            username: form.username,
            password: form.password,
            allowLocalHTTP: form.allowLocalHTTP
        )) { [weak self] outcome in
            guard let self,
                  self.libraryGeneration == requestGeneration,
                  self.currentSnapshot.selectedDestination == .library else { return }
            switch outcome {
            case let .preview(musicFolders, artists, albums):
                // An ending is final. `.preview` makes "a preview is not an ending"
                // unrepresentable; this is the other half. A preview delivered after this open's
                // authoritative result would replace a complete library with a track-less one —
                // measured against the real data source as `areTracksLoaded` true->false,
                // `tracks` 1->0 and restoration coverage `.wholeLibrary`->`.partial`. The
                // producer happens not to do that today, but ordering across two HTTP clients is
                // not something a consumer can assume, so it is enforced here.
                guard !self.libraryReadCompleted else { return }
                // The operation is deliberately NOT released and the refresh cadence is
                // deliberately NOT started: the authoritative read is still running. Releasing it
                // would leave a sync nothing can cancel, and starting the cadence here would
                // measure from first paint rather than from the last completed read — so a sync
                // slower than the cadence would have a refresh fired on top of it.
                self.publishLoadedLibrary(
                    musicFolders: musicFolders,
                    artists: artists,
                    albums: albums,
                    form: form,
                    status: self.currentSnapshot.accountConnection,
                    selection: selection
                )
            case let .loaded(musicFolders, artists, albums):
                self.activeLibraryOperation = nil
                self.libraryReadCompleted = true
                self.publishLoadedLibrary(
                    musicFolders: musicFolders,
                    artists: artists,
                    albums: albums,
                    form: form,
                    status: self.currentSnapshot.accountConnection,
                    selection: selection
                )
                self.scheduleLibraryRefresh()
            case let .failed(failure):
                self.activeLibraryOperation = nil
                self.publish(
                    state: .libraryError,
                    destination: .library,
                    form: form,
                    status: self.currentSnapshot.accountConnection,
                    libraryFailure: failure
                )
            case .cancelled:
                self.activeLibraryOperation = nil
            }
        }
        if libraryGeneration == requestGeneration,
           currentSnapshot.state == .libraryLoading {
            activeLibraryOperation = operation
        }
    }

    private func loadCommittedLibrary(
        from browser: any DulcetCommittedLibraryBrowsing,
        providerInstanceID: String,
        savedServerName: String,
        selection: DulcetLibrarySelection?
    ) {
        libraryGeneration += 1
        let requestGeneration = libraryGeneration
        let form = currentSnapshot.accountForm
        let status = savedAccountStatus(serverName: savedServerName)
        publish(
            state: .libraryLoading,
            destination: .library,
            form: form,
            status: status
        )
        let operation = browser.browseCommitted(providerInstanceID: providerInstanceID) {
                [weak self] outcome in
            guard let self,
                  self.libraryGeneration == requestGeneration,
                  self.currentSnapshot.selectedDestination == .library else { return }
            // Reading what is held changes nothing about the account, so the status is left as
            // it now stands: a connection running in place may have landed -- or failed -- while
            // the read ran, and what it said then is not to be overwritten by what was true
            // when the read began. Connecting lands by opening the library again, which moves
            // the generation on, so a read that reaches here never overwrites a connection.
            let status = self.currentSnapshot.accountConnection
            switch outcome {
            case let .preview(musicFolders, artists, albums):
                // A committed read is answered from the local database in one step, so this
                // cannot happen. It is handled as what `.preview` MEANS rather than folded in
                // with `.loaded`: the operation is not released and the read is not recorded as
                // complete. Conflating the two here was how the handle came to be released
                // before the case that decides whether releasing it is correct.
                self.publishLoadedLibrary(
                    musicFolders: musicFolders,
                    artists: artists,
                    albums: albums,
                    form: form,
                    status: status,
                    selection: selection
                )
            case let .loaded(musicFolders, artists, albums):
                self.activeLibraryOperation = nil
                self.libraryReadCompleted = true
                self.publishLoadedLibrary(
                    musicFolders: musicFolders,
                    artists: artists,
                    albums: albums,
                    form: form,
                    status: status,
                    selection: selection
                )
            case .failed:
                self.activeLibraryOperation = nil
                self.publish(
                    state: .accountSavedDisconnected,
                    destination: .library,
                    form: form,
                    status: status
                )
            case .cancelled:
                self.activeLibraryOperation = nil
            }
        }
        if libraryGeneration == requestGeneration,
           currentSnapshot.state == .libraryLoading {
            activeLibraryOperation = operation
        }
    }

    private func publishLoadedLibrary(
        musicFolders: [DulcetMusicFolder],
        artists: [DulcetArtist],
        albums: [DulcetAlbum],
        form: DulcetAccountConnectRequest,
        status: DulcetAccountConnectionStatus,
        selection: DulcetLibrarySelection?
    ) {
        libraryMusicFolders = musicFolders
        libraryArtists = artists
        libraryAlbums = albums.map { applyingDownloadStates(to: $0) }
        cancelAlbumTracks()
        selectedAlbumTracksFailure = nil
        // The catalog is whatever tracks are known right now, which after a first paint is
        // nothing. The controller decides whether that covers the saved queue; handing it a
        // catalog that does not is how a saved playback position gets thrown away.
        playbackController?.restorePersistedQueue(
            with: libraryAlbums.flatMap(\.tracks),
            catalogCoverage: libraryCatalogCoverage
        )
        if let selection {
            if presentLibrarySelection(selection) {
                return
            }
            publish(
                state: .libraryError,
                destination: .library,
                form: form,
                status: status,
                libraryFailure: DulcetLibraryFailure(kind: .protocol)
            )
            return
        }
        // A library open publishes more than once, and the later publication can land while the
        // person is reading an album or an artist. Put them back where they were rather than
        // throwing them out to the grid.
        if selection == nil, currentSnapshot.selectedDestination == .library {
            if currentSnapshot.state == .albumDetailMultiDisc,
               let id = currentSnapshot.selectedAlbum?.id,
               libraryAlbums.contains(where: { $0.id == id }) {
                presentAlbum(id, loadingTracks: true)
                return
            }
            if currentSnapshot.state == .artistDetail,
               let id = currentSnapshot.selectedArtist?.id,
               libraryArtists.contains(where: { $0.id == id }) {
                _ = presentLibrarySelection(.artist(id))
                return
            }
        }
        publish(
            state: albums.isEmpty && artists.isEmpty
                ? .emptyLibraryConnected
                : .libraryBrowse,
            destination: .library,
            form: form,
            status: status,
            musicFolders: musicFolders,
            artists: artists,
            albums: libraryAlbums
        )
    }

    /// Called only from a FINAL publication, so the cadence measures time since the library was
    /// last read in full — never time since a preview painted the grid.
    private func scheduleLibraryRefresh() {
        // The reader keeps its own windows fresh (§16.8); no library sync is scheduled beside it.
        guard !readerOwnsLibrary, case .connected = currentSnapshot.accountConnection else { return }
        libraryRefreshOperation = libraryRefreshScheduler.schedule(
            after: libraryRefreshCadence
        ) { [weak self] in
            guard let self else { return }
            self.libraryRefreshOperation = nil
            if self.currentSnapshot.selectedDestination == .library,
               case .connected = self.currentSnapshot.accountConnection {
                self.openLibrary(reason: .refresh)
            } else if case .connected = self.currentSnapshot.accountConnection {
                self.scheduleLibraryRefresh()
            }
        }
    }

    private func presentLibrarySelection(_ selection: DulcetLibrarySelection) -> Bool {
        switch selection {
        case let .album(id):
            guard libraryAlbums.contains(where: { $0.id == id }) else { return false }
            presentAlbum(id, loadingTracks: true)
        case let .artist(id):
            guard let artist = libraryArtists.first(where: { $0.id == id }) else { return false }
            publish(
                state: .artistDetail,
                destination: .library,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection,
                musicFolders: libraryMusicFolders,
                artists: libraryArtists,
                albums: libraryAlbums,
                selectedArtist: artist
            )
        }
        return true
    }

    /// Shows one album, and reads its track list if nobody has yet. The grid draws from the
    /// album list alone, so an album arrives here with `areTracksLoaded == false` and an empty
    /// `tracks` — the detail view shows its own loading row until this completes.
    private func presentAlbum(_ id: DulcetProviderItemID, loadingTracks: Bool) {
        // Album pages belong to the reader while it holds the account (`showReaderPage`).
        guard !readerOwnsLibrary else { return }
        cancelAlbumTracks()
        selectedAlbumTracksFailure = nil
        guard let album = libraryAlbums.first(where: { $0.id == id }) else { return }
        publishAlbumDetail(album)
        guard loadingTracks, !album.areTracksLoaded else { return }
        guard let loader = libraryBrowser as? any DulcetAlbumTracksLoading,
              case let .connected(account) = currentSnapshot.accountConnection else { return }
        albumTracksGeneration += 1
        let requestGeneration = albumTracksGeneration
        let form = currentSnapshot.accountForm
        let operation = loader.loadAlbumTracks(
            DulcetLibraryBrowseRequest(
                providerInstanceID: providerInstanceID ?? providerInstanceIDFactory(),
                normalizedServerURL: account.normalizedServerURL,
                username: form.username,
                password: form.password,
                allowLocalHTTP: form.allowLocalHTTP
            ),
            albumRawID: id.rawID
        ) { [weak self] outcome in
            guard let self, self.albumTracksGeneration == requestGeneration else { return }
            self.activeAlbumTracksOperation = nil
            switch outcome {
            case let .loaded(tracks):
                self.adoptAlbumTracks(tracks, for: id)
            case let .failed(failure):
                self.selectedAlbumTracksFailure = failure
                guard let album = self.libraryAlbums.first(where: { $0.id == id }) else { return }
                self.publishAlbumDetail(album)
            case .cancelled:
                break
            }
        }
        if albumTracksGeneration == requestGeneration {
            activeAlbumTracksOperation = operation
        }
    }

    private func adoptAlbumTracks(_ tracks: [DulcetTrack], for id: DulcetProviderItemID) {
        libraryAlbums = libraryAlbums.map { album in
            album.id == id
                ? applyingDownloadStates(to: album.adoptingLoadedTracks(tracks))
                : album
        }
        guard let album = libraryAlbums.first(where: { $0.id == id }) else { return }
        // A queue saved from this album can now be restored, because its tracks are known.
        playbackController?.restorePersistedQueue(
            with: libraryAlbums.flatMap(\.tracks),
            catalogCoverage: libraryCatalogCoverage
        )
        guard currentSnapshot.state == .albumDetailMultiDisc,
              currentSnapshot.selectedAlbum?.id == id else { return }
        publishAlbumDetail(album)
    }

    private func publishAlbumDetail(_ album: DulcetAlbum) {
        publish(
            state: .albumDetailMultiDisc,
            destination: .library,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection,
            musicFolders: libraryMusicFolders,
            artists: libraryArtists,
            albums: libraryAlbums,
            selectedAlbum: album,
            selectedAlbumTracksFailure: selectedAlbumTracksFailure
        )
    }

    /// A catalog assembled from albums that have not all been read cannot say an entry is gone.
    private var libraryCatalogCoverage: DulcetLibraryCatalogCoverage {
        libraryAlbums.allSatisfy(\.areTracksLoaded) ? .wholeLibrary : .partial
    }

    /// Redraws the library already held, without contacting the server.
    ///
    /// This deliberately publishes the GRID rather than restoring whichever album or artist was
    /// last open. `selectDestination(.library)` is also the only way back out of an album on this
    /// surface — there is no separate back action — so restoring the detail here would leave the
    /// grid unreachable.
    ///
    /// [emptyState] is what "nothing held" means to the caller. After a completed read it means
    /// the server has no library; while a read is still running it means nothing has arrived yet,
    /// and publishing an empty library over a read in progress would be a false answer.
    private func republishHeldLibrary(
        whenEmpty emptyState: DulcetPresentationState = .emptyLibraryConnected
    ) {
        publish(
            state: libraryAlbums.isEmpty && libraryArtists.isEmpty
                ? emptyState
                : .libraryBrowse,
            destination: .library,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection,
            musicFolders: libraryMusicFolders,
            artists: libraryArtists,
            albums: libraryAlbums
        )
    }

    /// Play All and Shuffle over the whole library. The album list arrives without track lists,
    /// so the albums nobody has read yet are read first, a few at a time, and the queue is built
    /// once every read has answered, from every track then known. An album whose read fails is
    /// left out; with no tracks at all nothing plays. Pressing again, or leaving the library,
    /// abandons the reads still running.
    private func playLibrary(shuffle: Bool) {
        cancelLibraryPlayReads()
        let unread = libraryAlbums.filter { !$0.areTracksLoaded }.map(\.id)
        guard !unread.isEmpty, libraryBrowser is any DulcetAlbumTracksLoading,
              case .connected = currentSnapshot.accountConnection else {
            beginLibraryPlayback(
                currentSnapshot.albums.flatMap(\.tracks) + currentSnapshot.looseTracks,
                shuffle: shuffle
            )
            return
        }
        libraryPlayShuffle = shuffle
        libraryPlayUnread = unread
        libraryPlayActive = true
        for _ in 0..<min(Self.libraryPlayConcurrentReads, unread.count) {
            guard readNextLibraryPlayAlbum() else { break }
        }
        finishLibraryPlayIfAnswered()
    }

    /// Starts the next unread album's read; false when there is none left to start.
    @discardableResult
    private func readNextLibraryPlayAlbum() -> Bool {
        guard !libraryPlayUnread.isEmpty,
              let loader = libraryBrowser as? any DulcetAlbumTracksLoading,
              case let .connected(account) = currentSnapshot.accountConnection else {
            libraryPlayUnread = []
            return false
        }
        let id = libraryPlayUnread.removeFirst()
        let generation = libraryPlayGeneration
        let form = currentSnapshot.accountForm
        libraryPlayOutstanding += 1
        let operation = loader.loadAlbumTracks(
            DulcetLibraryBrowseRequest(
                providerInstanceID: providerInstanceID ?? providerInstanceIDFactory(),
                normalizedServerURL: account.normalizedServerURL,
                username: form.username,
                password: form.password,
                allowLocalHTTP: form.allowLocalHTTP
            ),
            albumRawID: id.rawID
        ) { [weak self] outcome in
            guard let self, self.libraryPlayGeneration == generation else { return }
            self.libraryPlayOutstanding -= 1
            if case let .loaded(tracks) = outcome {
                self.adoptAlbumTracks(tracks, for: id)
            }
            if !self.readNextLibraryPlayAlbum() {
                self.finishLibraryPlayIfAnswered()
            }
        }
        if libraryPlayGeneration == generation {
            libraryPlayOperations.append(operation)
        }
        return true
    }

    private func finishLibraryPlayIfAnswered() {
        guard libraryPlayActive, libraryPlayUnread.isEmpty, libraryPlayOutstanding == 0 else { return }
        libraryPlayActive = false
        libraryPlayGeneration += 1
        libraryPlayOperations = []
        beginLibraryPlayback(
            libraryAlbums.flatMap(\.tracks) + currentSnapshot.looseTracks,
            shuffle: libraryPlayShuffle
        )
    }

    private func beginLibraryPlayback(_ tracks: [DulcetTrack], shuffle: Bool) {
        guard !tracks.isEmpty else { return }
        beginPlayback(DulcetPlaybackQueueIntent(
            tracks: tracks,
            sourceKind: .library,
            sourceID: nil,
            sourceDisplayName: DulcetStrings.library,
            startIndex: shuffle ? nil : 0,
            shuffle: shuffle
        ))
    }

    private func cancelLibraryPlayReads() {
        libraryPlayGeneration += 1
        libraryPlayActive = false
        libraryPlayUnread = []
        libraryPlayOutstanding = 0
        let operations = libraryPlayOperations
        libraryPlayOperations = []
        operations.forEach { $0.cancel() }
    }

    private func cancelAlbumTracks() {
        albumTracksGeneration += 1
        let operation = activeAlbumTracksOperation
        activeAlbumTracksOperation = nil
        operation?.cancel()
    }

    private func cancelLibraryBrowse() {
        libraryGeneration += 1
        let operation = activeLibraryOperation
        activeLibraryOperation = nil
        operation?.cancel()
        cancelAlbumTracks()
        cancelLibraryPlayReads()
    }

    private func cancelLibraryRefresh() {
        libraryRefreshOperation?.cancel()
        libraryRefreshOperation = nil
    }

    private func openSearch() {
        if readerOwnsLibrary {
            // The reader searches what this device has seen from the first character, and the
            // server alongside it when it can (§16.15): the search surface subscribes itself.
            publish(
                state: .searchIdle,
                destination: .search,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        guard case .connected = currentSnapshot.accountConnection else {
            publish(
                state: .searchIdle,
                destination: .search,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        if searchQuery.trimmedForSearch.count >= 2,
           searchResults.isEmpty,
           searchFailure == nil {
            // currentSnapshot.selectedDestination is still the OLD destination here: this method
            // runs before anything has published the move to .search, so pass the destination we
            // are switching to explicitly instead of letting startInitialSearch() read it back.
            startInitialSearch(debounce: false, destination: .search)
            return
        }
        let state: DulcetPresentationState = if searchQuery.trimmedForSearch.count < 2 {
            .searchIdle
        } else if searchResults.isEmpty {
            searchFailure == nil ? .searchEmpty : .searchError
        } else {
            .searchResults
        }
        publish(
            state: state,
            destination: .search,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection
        )
    }

    private func updateSearchQuery(_ query: String) {
        searchQuery = query
        searchResults = []
        searchConsumedRows = [:]
        searchHasMoreKinds = []
        searchLoadingMoreKind = nil
        searchFailure = nil
        cancelSearchRequest()
        guard currentSnapshot.selectedDestination == .search else { return }
        if readerOwnsLibrary {
            publish(
                state: .searchIdle,
                destination: .search,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        guard query.trimmedForSearch.count >= 2 else {
            publish(
                state: .searchIdle,
                destination: .search,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        startInitialSearch(debounce: true, destination: currentSnapshot.selectedDestination)
    }

    private func startInitialSearch(debounce: Bool, destination: DulcetSidebarDestination) {
        cancelSearchRequest()
        // `destination` is the destination this search is for, supplied explicitly by every
        // caller rather than read back from currentSnapshot.selectedDestination. retrySearch and
        // search-query updates only ever run while already on the search screen, so they pass the
        // current snapshot's destination and this guard is exactly as protective as before.
        // openSearch()'s fast path is different: it can run before the switch to .search has
        // published anything at all, so it passes the destination it is switching TO instead of
        // reading a snapshot that has not caught up yet.
        // The reader's search surface subscribes itself (§16.15); a second server search here
        // would read the same query twice.
        guard !readerOwnsLibrary,
              destination == .search,
              case .connected = currentSnapshot.accountConnection,
              searchQuery.trimmedForSearch.count >= 2 else { return }
        searchResults = []
        searchConsumedRows = [:]
        searchHasMoreKinds = []
        searchLoadingMoreKind = nil
        searchFailure = nil
        publish(
            state: .searchLoading,
            destination: destination,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection
        )
        let requestGeneration = searchGeneration
        searchDebounceTask = Task { [weak self] in
            guard let self else { return }
            if debounce {
                try? await Task.sleep(for: searchDebounce)
            }
            guard !Task.isCancelled, searchGeneration == requestGeneration else { return }
            beginSearchPage(kind: nil, requestGeneration: requestGeneration)
        }
    }

    private func loadMoreSearchResults(_ kind: DulcetSearchResultKind) {
        guard !readerOwnsLibrary,
              currentSnapshot.selectedDestination == .search,
              searchHasMoreKinds.contains(kind),
              activeSearchOperation == nil,
              searchDebounceTask == nil else { return }
        searchLoadingMoreKind = kind
        searchFailure = nil
        publish(
            state: .searchResults,
            destination: .search,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection
        )
        beginSearchPage(kind: kind, requestGeneration: searchGeneration)
    }

    private func beginSearchPage(
        kind: DulcetSearchResultKind?,
        requestGeneration: Int
    ) {
        searchDebounceTask = nil
        guard let serverSearch,
              case let .connected(account) = currentSnapshot.accountConnection else {
            searchFailure = DulcetSearchFailure(kind: .capability)
            publish(
                state: searchResults.isEmpty ? .searchError : .searchResults,
                destination: .search,
                form: currentSnapshot.accountForm,
                status: currentSnapshot.accountConnection
            )
            return
        }
        let instanceID = providerInstanceID ?? providerInstanceIDFactory()
        providerInstanceID = instanceID
        let form = currentSnapshot.accountForm
        let request = DulcetSearchPageRequest(
            providerInstanceID: instanceID,
            normalizedServerURL: account.normalizedServerURL,
            username: form.username,
            password: form.password,
            allowLocalHTTP: form.allowLocalHTTP,
            query: searchQuery.trimmedForSearch,
            artistCount: kind == nil || kind == .artist ? Self.searchPageSize : 0,
            artistOffset: kind == .artist ? searchConsumedRows[.artist, default: 0] : 0,
            albumCount: kind == nil || kind == .album ? Self.searchPageSize : 0,
            albumOffset: kind == .album ? searchConsumedRows[.album, default: 0] : 0,
            trackCount: kind == nil || kind == .track ? Self.searchPageSize : 0,
            trackOffset: kind == .track ? searchConsumedRows[.track, default: 0] : 0
        )
        let operation = serverSearch.search(request) { [weak self] outcome in
            guard let self,
                  searchGeneration == requestGeneration,
                  currentSnapshot.selectedDestination == .search else { return }
            activeSearchOperation = nil
            searchLoadingMoreKind = nil
            switch outcome {
            case let .loaded(page):
                searchFailure = nil
                if let kind {
                    searchConsumedRows[kind, default: 0] += page.consumedRowCount(for: kind)
                    appendOrReplace(page.results)
                    setHasMore(page.hasMore(for: kind), for: kind)
                } else {
                    for resultKind in DulcetSearchResultKind.allCases {
                        searchConsumedRows[resultKind] = page.consumedRowCount(for: resultKind)
                    }
                    searchResults = page.results
                    searchHasMoreKinds = Set(DulcetSearchResultKind.allCases.filter(page.hasMore))
                }
                publish(
                    state: searchResults.isEmpty ? .searchEmpty : .searchResults,
                    destination: .search,
                    form: form,
                    status: currentSnapshot.accountConnection
                )
            case let .failed(failure):
                searchFailure = failure
                publish(
                    state: searchResults.isEmpty ? .searchError : .searchResults,
                    destination: .search,
                    form: form,
                    status: currentSnapshot.accountConnection
                )
            case .cancelled:
                break
            }
        }
        if searchGeneration == requestGeneration,
           currentSnapshot.selectedDestination == .search {
            activeSearchOperation = operation
        }
    }

    private func cancelSearchRequest() {
        searchGeneration += 1
        searchDebounceTask?.cancel()
        searchDebounceTask = nil
        activeSearchOperation?.cancel()
        activeSearchOperation = nil
        searchLoadingMoreKind = nil
    }

    private func appendOrReplace(_ incoming: [DulcetSearchResult]) {
        for result in incoming {
            if let index = searchResults.firstIndex(where: { $0.id == result.id }) {
                searchResults[index] = result
            } else {
                searchResults.append(result)
            }
        }
    }

    private func setHasMore(_ hasMore: Bool, for kind: DulcetSearchResultKind) {
        if hasMore {
            searchHasMoreKinds.insert(kind)
        } else {
            searchHasMoreKinds.remove(kind)
        }
    }

    private func activateSearchResult(_ id: DulcetProviderItemID) {
        guard currentSnapshot.selectedDestination == .search,
              let result = searchResults.first(where: { $0.id == id }) else { return }
        switch result.kind {
        case .track:
            guard let track = result.playableTrack else { return }
            // Alone: AutoPlay goes on from it (§14.8).
            beginPlayback(DulcetPlaybackQueueIntent(
                tracks: [track],
                sourceKind: .search,
                sourceID: nil,
                sourceDisplayName: DulcetStrings.search,
                startIndex: 0,
                shuffle: false
            ))
        case .album:
            cancelSearchRequest()
            // Showing one album from a search result is navigation, not a reason to re-read.
            openLibrary(reason: .entered, selecting: .album(id))
        case .artist:
            cancelSearchRequest()
            openLibrary(reason: .entered, selecting: .artist(id))
        }
    }

    private func removeAccount(
        replacing replacementID: String? = nil,
        discarding agreed: Int64? = 0,
        askAgain: @escaping @MainActor (Int64?) -> Void = { _ in },
        afterRemoval: (@MainActor () -> Void)? = nil
    ) {
        endProtectedDataWait()
        cancelLocalNetworkWatch()
        guard accountRemovalStatus != .removing, replacementID != nil || hasRemovableAccount else { return }
        if replacementID == nil {
            generation += 1
            if let providerInstanceID {
                do { finishStaging = try credentialStore?.stageSignOut(providerInstanceID) }
                catch {
                    accountRemovalStatus = .failed
                    publishAccountRemovalState(state: .accountRemovalError, status: currentSnapshot.accountConnection)
                    return
                }
            }
        }
        let removalGeneration = generation
        let connectedStatus = currentSnapshot.accountConnection
        accountRemovalStatus = .removing
        pendingHTTP = nil
        publishAccountRemovalState(
            state: .accountRemoving,
            status: connectedStatus
        )

        activeOperation?.cancel()
        activeOperation = nil
        cancelLibraryBrowse()
        cancelLibraryRefresh()
        cancelSearchRequest()
        let removedServerID = replacementID ?? providerInstanceID
        let removingCurrent = removedServerID == providerInstanceID
        if removingCurrent {
            forgetArtworkOwners()
            playbackController?.disconnect()
        }
        let cacheRemover = artworkFetcher as? any DulcetArtworkCacheRemoving
        let removalID = UUID()
        accountRemovalID = removalID
        let downloadController = downloadController
        let removeSaved = removeSavedAccountData
        let session = librarySession
        let countChanges = countAccountPendingChanges
        // Independent tasks are intentional: a task group would wait forever for a
        // cleanup adapter that ignores cancellation, even after its timeout won.
        watchRemovalStep("reader", id: removalID)
        accountRemovalTask = Task { [weak self] in
            await withTaskCancellationHandler {
                // Production can count durable changes after the last reader write. Adapters
                // without a database counter need their reader for the final count.
                var latest: Int64? = 0
                if let session {
                    if countChanges == nil, session.reader != nil, session.account?.providerInstanceID == removedServerID {
                        latest = await withCheckedContinuation { done in
                            session.pendingChangeCount { done.resume(returning: $0.count) }
                        }
                    }
                    guard self?.accountRemovalID == removalID, !Task.isCancelled else { return }
                    await withCheckedContinuation { continuation in
                        if removingCurrent {
                            session.close(discardPages: false) { continuation.resume() }
                        } else {
                            session.waitForDetachedReaders { continuation.resume() }
                        }
                    }
                }
                guard let self, self.accountRemovalID == removalID, !Task.isCancelled else { return }
                if let removedServerID, let playback = self.playbackController {
                    self.watchRemovalStep("plays", id: removalID)
                    await playback.retirePlayDelivery(serverID: removedServerID)
                    guard self.accountRemovalID == removalID, !Task.isCancelled else { return }
                }
                guard self.generation == removalGeneration else {
                    self.failAccountRemoval(removalID)
                    return
                }
                if let removedServerID, let countChanges { latest = countChanges(removedServerID) }
                if let agreed, latest.map({ $0 > agreed }) ?? true {
                    self.recoverAccount(askingAgain: true)
                    askAgain(latest)
                    return
                }
                let downloadsRemoved: Bool
                if let removedServerID, let removeSaved {
                    self.watchRemovalStep("transfers", id: removalID)
                    downloadsRemoved = await removeSaved(removedServerID) {
                        guard self.accountRemovalID == removalID, self.generation == removalGeneration,
                              !Task.isCancelled else { return 0 }
                        self.accountRemovalWatchdog?.cancel()
                        self.accountRemovalWatchdog = nil
                        self.removalStep = "files_and_rows"
                        self.removalStepStarted = .now
                        let duration = self.accountRemovalTimeout.components
                        return duration.seconds * 1_000 + duration.attoseconds / 1_000_000_000_000_000
                    }
                } else if removingCurrent, let downloadController {
                    self.watchRemovalStep("transfers", id: removalID)
                    downloadsRemoved = await downloadController.removeAccountData()
                } else {
                    downloadsRemoved = true
                }
                guard self.accountRemovalID == removalID else { return }
                guard downloadsRemoved else {
                    self.failAccountRemoval(removalID)
                    return
                }
                // From here even a credential timeout must land on the signed-out screen.
                self.committedRemoval = { [weak self] in
                    guard let self else { return }
                    if let removedServerID {
                        self.artworkMemoryCache.remove(serverID: removedServerID)
#if !os(tvOS)
                        DulcetCollage.shown.remove(serverID: removedServerID)
#endif
                        cacheRemover?.removeCachedArtwork(serverID: removedServerID)
                    }
                    if removedServerID == self.providerInstanceID { session?.discardStoredPages() }
                    if let afterRemoval, self.generation == removalGeneration {
                        self.endRemoval()
                        afterRemoval()
                    } else {
                        self.finishAccountRemoval()
                    }
                }
                self.watchRemovalStep("credential", id: removalID)
                if let removedServerID { self.onQueueRemoved?(removedServerID) }
                if removingCurrent { self.onAccountEnding?() }
                do {
                    try await self.credentialStore?.deleteRetiredAccount(removedServerID)
                } catch {
                    self.failAccountRemoval(removalID)
                    return
                }
                guard self.accountRemovalID == removalID else { return }
                self.completeCommittedRemoval()
            } onCancel: { [weak self] in
                Task { @MainActor [weak self] in
                    guard self?.removalStep != "files_and_rows" else { return }
                    self?.failAccountRemoval(removalID)
                }
            }
        }
    }

    private func completeCommittedRemoval() {
        finishStaging?(true)
        finishStaging = nil
        let completion = committedRemoval
        committedRemoval = nil
        completion?()
    }

    private func watchRemovalStep(_ step: String, id: UUID) {
        guard accountRemovalID == id else { return }
        accountRemovalWatchdog?.cancel()
        removalStep = step
        removalStepStarted = .now
        let deadline = removalStepStarted + accountRemovalTimeout
        accountRemovalWatchdog = Task { [weak self] in
            do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
            guard !Task.isCancelled else { return }
            self?.failAccountRemoval(id)
        }
    }

    private func logRemovalFailure() {
        let elapsed = removalStepStarted.duration(to: .now)
        let deleted = switch removalStep {
        case "credential": "yes"
        case "files_and_rows": "possible"
        default: "no"
        }
        NSLog("account_removal_failed step=\(removalStep) elapsed=\(elapsed) deleted=\(deleted)")
    }

    /// Cancels presentation-owned cleanup without waiting for adapter cooperation.
    /// Internal cancellation boundary; no presentation action exposes it yet.
    func cancelAccountRemoval() {
        guard removalStep != "files_and_rows" else { return }
        accountRemovalTask?.cancel()
    }

    private func failAccountRemoval(_ removalID: UUID) {
        guard accountRemovalID == removalID else { return }
        logRemovalFailure()
        if committedRemoval != nil {
            completeCommittedRemoval()
            return
        }
        recoverAccount(askingAgain: false)
    }

    private func recoverAccount(askingAgain: Bool) {
        finishStaging?(false)
        finishStaging = nil
        accountRemovalID = nil
        accountRemovalWatchdog?.cancel()
        accountRemovalWatchdog = nil
        accountRemovalTask?.cancel()
        accountRemovalTask = nil
        // A different library is still untrusted. Keep the old music playable offline.
        if removingActiveAccount {
            let quarantined = questionedServerID != nil && !replacementAllowsSending
            if case let .connected(account) = openAccount.status, !quarantined {
                configurePlayback(account: account, request: openAccount.form)
                openConnectedReader(account: account, request: openAccount.form)
            } else {
                reopenOffline()
            }
        }
        accountRemovalStatus = askingAgain ? .idle : .failed
        if askingAgain { savedReconnectEnabled = true }
        publishAccountRemovalState(
            state: askingAgain ? currentSnapshot.accountConnection.accountPresentationState : .accountRemovalError,
            status: currentSnapshot.accountConnection
        )
        if accountBehindForm?.pageIsClosed == true { accountPageClosed() }
    }

    /// The refused account stays, and with it what is downloaded.
    private func reopenOffline() {
        guard let providerInstanceID, let saved = try? credentialStore?.load() else { return }
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID, normalizedServerURL: saved.serverURL,
            username: saved.username, password: saved.password, allowLocalHTTP: saved.allowLocalHTTP,
            credentialGeneration: credentialStore?.credentialGeneration ?? 0)
        downloadController?.configure(account: account)
        playbackController?.configureOffline(account: account)
        librarySession?.open(account: Self.readerAccount(request: saved, normalizedServerURL: saved.serverURL, providerInstanceID: providerInstanceID), mode: .deviceOnly)
    }

    private func clearSwitchedAccountTransientState() {
        cancelLibraryBrowse()
        cancelLibraryRefresh()
        cancelSearchRequest()
        libraryMusicFolders = []
        libraryArtists = []
        libraryAlbums = []
        libraryReadCompleted = false
        searchQuery = ""
        searchResults = []
        searchConsumedRows = [:]
        searchHasMoreKinds = []
        searchLoadingMoreKind = nil
        searchFailure = nil
    }

    private func endRemoval() {
        accountRemovalID = nil
        accountRemovalWatchdog?.cancel()
        accountRemovalWatchdog = nil
        accountRemovalTask = nil
        accountRemovalStatus = .idle
    }

    private func finishAccountRemoval() {
        addingServer = false
        switchingToServerID = nil
        passwordFrom = nil
        endRemoval()
        providerInstanceID = nil
        savedServerName = nil
        accountBehindForm = nil
        restorationTrackIDs = []
        playbackController?.disconnect()
        libraryMusicFolders = []
        libraryArtists = []
        libraryAlbums = []
        libraryReadCompleted = false
        searchQuery = ""
        searchResults = []
        searchConsumedRows = [:]
        searchHasMoreKinds = []
        searchLoadingMoreKind = nil
        searchFailure = nil
        let form = formAfterDemo ?? .empty
        formAfterDemo = nil
        publish(
            state: .accountConnectIdle,
            destination: .settings,
            form: form,
            status: .idle
        )
    }

    private func quarantineServerIdentity() {
        guard !handlingIdentityRejection else { return }
        handlingIdentityRejection = true
        defer { handlingIdentityRejection = false }
        librarySession?.rejectServerIdentity()
        if let providerInstanceID {
            if rejectedArtworkServerIDs.insert(providerInstanceID).inserted { retireArtworkWork() }
            (artworkFetcher as? any DulcetArtworkRemoteAccessControlling)?.rejectServerIdentity(serverID: providerInstanceID)
        }
        playbackController?.rejectServerIdentity()
        downloadController?.rejectServerIdentity()
        // Behind another form it is asked again once the page closes.
        if let savedServerName { accountBehindForm?.status = .saved(serverName: savedServerName) }
    }

    private func handleServerIdentityChanged() {
        guard accountRemovalStatus == .idle, !handlingIdentityRejection else { return }
        quarantineServerIdentity()
        guard accountBehindForm == nil, pendingConnection == nil, currentSnapshot.accountConnection != .connecting,
              // Somebody is typing the password for a new server.
              !savedAddressHasAnotherServer || currentSnapshot.accountForm.password.isEmpty,
              let saved = try? credentialStore?.load() else { return }
        submitActive(saved)
    }

    private func configurePlayback(
        account: DulcetConnectedAccountSummary,
        request: DulcetAccountConnectRequest
    ) {
        guard let providerInstanceID else { return }
        rejectedArtworkServerIDs.remove(providerInstanceID)
        (artworkFetcher as? any DulcetArtworkRemoteAccessControlling)?.acceptServerIdentity(serverID: providerInstanceID)
        configureDownloads(account: account, request: request)
        playbackController?.configure(account: DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: account.normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHTTP: request.allowLocalHTTP,
            credentialGeneration: credentialStore?.credentialGeneration ?? 0
        ))
    }

    private func configureDownloads(
        account: DulcetConnectedAccountSummary,
        request: DulcetAccountConnectRequest
    ) {
        guard let providerInstanceID else { return }
        downloadController?.configure(account: DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: account.normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHTTP: request.allowLocalHTTP,
            credentialGeneration: credentialStore?.credentialGeneration ?? 0
        ))
        if let allowed = account.canDownload { downloadController?.rememberDownloadAccess(allowed) }
        downloadController?.setAutomaticDownloadContactPermitted(true)
    }

    private func beginPlayback(_ intent: DulcetPlaybackQueueIntent) {
        guard let playbackController else { return }
        playbackController.replaceQueueAndPlay(intent)
        receivePlaybackPresentation(
            playbackController.currentPresentation,
            selectNowPlaying: playbackStartNavigation == .showNowPlaying
        )
    }

    private func receivePlaybackPresentation(
        _ presentation: DulcetPlaybackPresentation,
        selectNowPlaying: Bool = false
    ) {
        latestPlaybackPresentation = presentation
        presentation.nowPlaying.map { librarySession?.played($0) }
        librarySession?.playbackLoads(presentation.status == .preparing || presentation.nowPlaying?.phase == .buffering)
        let destination = selectNowPlaying ? .nowPlaying : currentSnapshot.selectedDestination
        let state: DulcetPresentationState
        if destination == .nowPlaying {
            state = switch presentation.status {
            case .unavailable:
                .nowPlayingUnavailable
            case .preparing:
                .nowPlayingPreparing
            case .ready:
                presentation.nowPlaying == nil ? .nowPlayingFailed : .nowPlaying
            case .failed:
                .nowPlayingFailed
            }
        } else {
            state = currentSnapshot.state
        }
        publish(
            state: state,
            destination: destination,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection,
            musicFolders: currentSnapshot.musicFolders,
            artists: currentSnapshot.artists,
            albums: currentSnapshot.albums,
            selectedAlbum: currentSnapshot.selectedAlbum,
            // A playback update lands on whatever surface is showing. Leaving these out
            // emptied an artist page and dropped an album's track-list failure on every tick.
            selectedArtist: currentSnapshot.selectedArtist,
            libraryFailure: currentSnapshot.libraryFailure,
            selectedAlbumTracksFailure: currentSnapshot.selectedAlbumTracksFailure
        )
    }

    private func applyingDownloadStates(to album: DulcetAlbum) -> DulcetAlbum {
        guard let downloadController else { return album }
        return album.replacingTracks(album.tracks.map { track in
            track.replacingDownloadState(downloadController.status(for: track.id))
        })
    }

    private func receiveDownloadState(
        _ state: DulcetDownloadState,
        for id: DulcetProviderItemID
    ) {
        if downloadMarksRead != nil { reportedDuringRead.insert(id) }
        setDownloadMark(state, for: id)
        librarySession?.reader?.downloadsChanged()
        playbackController?.localMediaChanged()
        downloadStateChangeHandler?()
        libraryAlbums = libraryAlbums.map { album in
            album.replacingTracks(album.tracks.map { track in
                track.id == id ? track.replacingDownloadState(state) : track
            })
        }
        let selectedAlbum = currentSnapshot.selectedAlbum.flatMap { selected in
            libraryAlbums.first(where: { $0.id == selected.id })
        }
        publish(
            state: currentSnapshot.state,
            destination: currentSnapshot.selectedDestination,
            form: currentSnapshot.accountForm,
            status: currentSnapshot.accountConnection,
            musicFolders: currentSnapshot.musicFolders,
            artists: currentSnapshot.artists,
            albums: libraryAlbums,
            selectedAlbum: selectedAlbum,
            selectedArtist: currentSnapshot.selectedArtist,
            libraryFailure: currentSnapshot.libraryFailure,
            selectedAlbumTracksFailure: currentSnapshot.selectedAlbumTracksFailure
        )
    }

    private func dismissAccountRemovalFailure() {
        guard accountRemovalStatus == .failed, hasRemovableAccount || pendingConnection != nil else { return }
        formAfterDemo = nil
        if let questionedServerID {
            libraryQuestionAnswered(questionedServerID)
            clearReplacementQuestion()
            endDroppedKeys()
        }
        accountRemovalStatus = .idle
        let status: DulcetAccountConnectionStatus
        if case .connecting = currentSnapshot.accountConnection, let savedServerName {
            status = .saved(serverName: savedServerName)
        } else {
            status = currentSnapshot.accountConnection
        }
        publishAccountRemovalState(
            state: status.accountPresentationState,
            status: status
        )
        if case .connected = status { return }
        // Not with what somebody has begun to type: the open account is asked again once the page closes.
        if savedServerName != nil, accountBehindForm == nil {
            savedReconnectEnabled = true
            requestSavedReconnect()
        }
    }

    private func publishAccountRemovalState(
        state: DulcetPresentationState,
        status: DulcetAccountConnectionStatus
    ) {
        publish(
            state: state,
            destination: .settings,
            form: currentSnapshot.accountForm,
            status: status,
            musicFolders: currentSnapshot.musicFolders,
            artists: currentSnapshot.artists,
            albums: currentSnapshot.albums,
            selectedAlbum: currentSnapshot.selectedAlbum,
            libraryFailure: currentSnapshot.libraryFailure
        )
    }
}

extension DulcetAccountDataSource: DulcetDownloadStateReading {
    public func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool {
        downloadController?.albumHasDownloadsWaitingForWiFi(albumID) == true
    }

    public func downloadState(for id: DulcetProviderItemID) -> DulcetDownloadState {
        if let mark = downloadMarks[id] { return mark.state }
        guard let downloadController else { return .notDownloaded }
        let mark = DownloadMark(downloadController.status(for: id))
        downloadMarks[id] = mark
        return mark.state
    }

    private func setDownloadMark(_ state: DulcetDownloadState, for id: DulcetProviderItemID) {
        guard let mark = downloadMarks[id] else { downloadMarks[id] = DownloadMark(state); return }
        if mark.state != state { mark.state = state }
    }

    private func readDownloadMarksAgain() {
        guard downloadMarksRead == nil else { refreshMarksAgain = true; return }
        guard let downloadController else { return }
        downloadMarksRead = Task { @MainActor [weak self] in
            while let self, !Task.isCancelled {
                refreshMarksAgain = false
                reportedDuringRead.removeAll()
                let states = await downloadController.readStatuses(for: Array(downloadMarks.keys))
                guard !Task.isCancelled else { return }
                // A song can finish while the snapshot is being read.
                for (id, state) in states where !reportedDuringRead.contains(id) { setDownloadMark(state, for: id) }
                downloadStateChangeHandler?()
                if !refreshMarksAgain {
                    downloadMarksRead = nil
                    reportedDuringRead.removeAll()
                    return
                }
            }
        }
    }

    /// Another account: whatever is still on screen asks again.
    private func forgetDownloadMarks() {
        downloadMarksRead?.cancel()
        downloadMarksRead = nil
        reportedDuringRead.removeAll()
        let old = downloadMarks
        downloadMarks = [:]
        for mark in old.values where mark.state != .notDownloaded { mark.state = .notDownloaded }
    }

    public func setDownloadStateChangeHandler(_ handler: @escaping @MainActor () -> Void) {
        downloadStateChangeHandler = handler
    }
}

extension DulcetAccountDataSource: DulcetLibraryNavigating, DulcetQueueIdentifying {
    public var queueGeneration: Int {
        (playbackController as? any DulcetQueueIdentifying)?.queueGeneration ?? 0
    }

    /// Resolves against the library read that is held, never against the network: a link is
    /// offered only for an artist the library already lists, so following it cannot start a read
    /// that ends on an error page.
    public func libraryArtistID(for credit: DulcetCredit) -> DulcetProviderItemID? {
        if readerOwnsLibrary {
            // The reader opens any artist the server names, seen or not.
            return credit.id
        }
        if let id = credit.id, libraryArtists.contains(where: { $0.id == id }) {
            return id
        }
        let named = libraryArtists.filter { $0.name == credit.name }
        return named.count == 1 ? named[0].id : nil
    }

    /// The reader supplies the album's identity directly. Older or ambiguous sources fall back to
    /// an album already holding the track, or exactly one album with that title — narrowed by shared
    /// artist names when titles repeat. "Greatest Hits" by two artists resolves to neither rather
    /// than to the wrong one.
    public func libraryAlbumID(for track: DulcetTrack) -> DulcetProviderItemID? {
        if readerOwnsLibrary, let albumID = track.albumID {
            return albumID
        }
        if let holding = libraryAlbums.first(where: { album in
            album.tracks.contains(where: { $0.id == track.id })
        }) {
            return holding.id
        }
        guard let title = track.albumTitle, !title.isEmpty else { return nil }
        let titled = libraryAlbums.filter { $0.title == title }
        if titled.count == 1 { return titled[0].id }
        let artists = Set(track.credits.map(\.name))
        let credited = titled.filter { album in
            !artists.isDisjoint(with: album.credits.map(\.name))
        }
        return credited.count == 1 ? credited[0].id : nil
    }

    public var queueEditingEnabled: Bool {
        playbackController is any DulcetQueueEditing
    }
}

extension DulcetAccountDataSource: DulcetArtworkLoading {
    public func cachedArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        allowingOtherSizes: Bool
    ) -> CGImage? {
        guard reference.serverID == providerInstanceID, accountRemovalID == nil else { return nil }
        guard let key = pictureKey(for: reference, bucket: sizeBucket, otherSizes: allowingOtherSizes) else { return nil }
        return artworkMemoryCache.image(for: key, allowingOtherSizes: false)
    }

    public func bringStoredArtwork(_ pictures: [(reference: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket)], within limit: Duration) {
        guard let providerInstanceID, accountRemovalID == nil, let fetcher = artworkFetcher as? any DulcetStoredArtworkReading else { return }
        let keys = Set(pictures.compactMap { picture -> DulcetArtworkCacheKey? in
            guard picture.reference.serverID == providerInstanceID,
                  let key = picture.reference.artworkKey ?? picture.reference.owners.lazy.compactMap({ self.ownerArtworkKeys[$0] }).first
            else { return nil }
            return DulcetArtworkCacheKey(serverID: providerInstanceID, artworkKey: key, sizeBucket: picture.bucket)
        }).filter { artworkMemoryCache.data(for: $0) == nil }
        guard !keys.isEmpty else { return }
        let read = fetcher.storedArtworkReader(serverID: providerInstanceID)
        let found = DulcetStoredArtwork(count: keys.count)
        for key in keys {
            Task.detached(priority: .userInitiated) {
                guard let data = await read(key),
                      let image = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: key.sizeBucket.rawValue)
                else { return found.add(nil) }
                found.add(DulcetReadPicture(key: key, data: data, image: image))
            }
        }
        for picture in found.pictures(within: limit) { artworkMemoryCache.insert(picture.data, image: picture.image, for: picture.key) }
    }

    public func artworkData(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket) -> (key: DulcetArtworkCacheKey, data: Data)? {
        guard reference.serverID == providerInstanceID, accountRemovalID == nil,
              let key = pictureKey(for: reference, bucket: sizeBucket, otherSizes: true),
              let data = artworkMemoryCache.data(for: key) else { return nil }
        return (key, data)
    }

    public func bringArtwork(_ pictures: [DulcetReadPicture]) {
        guard accountRemovalID == nil else { return }
        for picture in pictures where picture.key.serverID == providerInstanceID {
            if artworkMemoryCache.data(for: picture.key) == nil {
                artworkMemoryCache.insert(picture.data, image: picture.image, for: picture.key)
            }
            guard let owner = picture.owner else { continue }
            if !picture.key.isMade {
                if ownerArtworkKeys[owner] == nil { ownerArtworkKeys[owner] = picture.key.artworkKey }
            } else if case let .album(album) = owner, madeCovers[album.rawID] == nil {
                // Not settled: once connected, the album is asked again whether it has a cover by now.
                madeCovers[album.rawID] = (picture.key.artworkKey, false)
            }
        }
    }

    private func pictureKey(for reference: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket,
                            otherSizes: Bool) -> DulcetArtworkCacheKey? {
        // A song on a known album never borrows its artist's picture here: its album's made cover
        // is on the way, and two pictures would flash past.
        let owners = reference.albumID == nil ? reference.owners : Array(reference.owners.prefix(1))
        let keys = ([reference.artworkKey] + owners.map { ownerArtworkKeys[$0] }).compactMap { $0 }
            .map { DulcetArtworkCacheKey(serverID: reference.serverID, artworkKey: $0, sizeBucket: bucket) }
            + (reference.albumID.flatMap { madeCovers[$0] }.map { [madeKey($0.key, server: reference.serverID, bucket)] } ?? [])
        for key in keys {
            if let match = artworkMemoryCache.matchingKey(key, allowingOtherSizes: otherSizes,
                    accepting: { !reference.isSong || Self.isSongPicture($0) }) { return match }
        }
        return nil
    }

    private func rememberArtworkKey(_ key: String?, for owner: DulcetArtworkOwner) {
        guard let key, owner.id.providerInstanceID == providerInstanceID else { return }
        if ownerArtworkKeys.count >= 512 && ownerArtworkKeys[owner] == nil {
            ownerArtworkKeys.removeAll(keepingCapacity: true)
        }
        if case let .album(album) = owner, ownerArtworkKeys[owner] != key,
           madeCovers[album.rawID] != nil || madeCoverJobs.contains(where: { $0.album == album.rawID }) {
            madeCoverStandsIn(forKey: key, album: album.rawID)
        }
        ownerArtworkKeys[owner] = key
    }

    private func forgetArtworkOwners() {
        retireArtworkWork()
        ownerArtworkKeys = [:]
        madeCovers = [:]
        albumsShowingMadeCover = [:]
        standInChecks = [:]
        albumsAskedForOwnCover = []
    }

    public func setArtworkReplacedHandler(_ handler: @escaping @MainActor () -> Void) {
        artworkReplacedHandler = handler
    }

    private func artworkWasReplaced(_ change: DulcetArtworkChange) {
        artworkReplacedHandler?()
        onArtworkReplaced?(change)
    }

    public func isMadeCover(_ reference: DulcetArtworkReference) -> Bool {
        guard reference.serverID == providerInstanceID else { return false }
        return pictureKey(for: reference, bucket: .pixels512, otherSizes: true)?.isMade == true
    }

    private static func isSongPicture(_ image: CGImage) -> Bool {
        !DulcetStockAlbumImage.isStock(image) && !DulcetStockArtistImage.isStock(image)
    }

    public func cachedSystemArtwork(_ reference: DulcetArtworkReference) -> Data? {
        guard reference.serverID == providerInstanceID, accountRemovalID == nil,
              let key = pictureKey(for: reference, bucket: .pixels512, otherSizes: true) else { return nil }
        return artworkMemoryCache.data(for: key)
    }

    public func loadArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        loadArtwork(reference, sizeBucket: sizeBucket, cachedOnly: false, completion: completion)
    }

    public func loadPhoto(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        let generation = artworkGeneration
        guard acceptsArtwork(reference, generation: generation), let artworkKey = reference.artworkKey, let artworkFetcher else {
            completion(.unavailable)
            return nil
        }
        return artworkFetcher.fetch(artworkRequest(reference, sizeBucket: sizeBucket, purpose: .photo)) { [weak self] outcome in
            guard let data = outcome.imageData else { return completion(outcome) }
            let bucket = if case let .loadedFromOtherSize(_, other) = outcome { other } else { sizeBucket }
            // In memory before the page hears of it, so the photo is there in the frame that shows it.
            Task { @MainActor [weak self] in
                let image = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: bucket.rawValue)
                guard let self, self.acceptsArtwork(reference, generation: generation) else { return completion(.cancelled) }
                guard let image else { return completion(.failed) }
                self.artworkMemoryCache.insert(data, image: image,
                    for: DulcetArtworkCacheKey(serverID: reference.serverID, artworkKey: artworkKey, sizeBucket: bucket))
                completion(outcome)
            }
        }
    }

    public func loadArtwork(
        _ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket, cachedOnly: Bool,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        let generation = artworkGeneration
        guard acceptsArtwork(reference, generation: generation) else { completion(.unavailable); return nil }
        guard reference.isSong else {
            guard let key = reference.artworkKey else { completion(.unavailable); return nil }
            return loadCover(key, server: reference.serverID, sizeBucket: sizeBucket, localOnly: cachedOnly, completion: completion)
        }
        let waitForAccount = installingAuthenticatedAccount && !cachedOnly && !currentSnapshot.accountConnected
        return DulcetSongArtworkLoad(reference: reference, sizeBucket: sizeBucket, startAfterCurrentTurn: waitForAccount, lookup: { [weak self] owner, tried, answer in
            guard let self, self.acceptsArtwork(reference, generation: generation) else { answer(.missing); return nil }
            let known = self.ownerArtworkKeys[owner]
            if let known, !tried.contains(known) { answer(.key(known)); return nil }
            guard let session = self.librarySession, session.account?.providerInstanceID == reference.serverID,
                  let reader = session.reader as? any DulcetArtworkMetadataReading else {
                answer(known.map { .key($0) } ?? .missing)
                return nil
            }
            let fromDevice = cachedOnly || !session.isOnline || !self.reconnectReachable
            let album = owner.id.rawID
            if let known {
                // A song may have lent its album the cover that just turned out to be a stock
                // image. The album is asked once whether it has its own.
                guard case .album = owner, !fromDevice, !self.artworkIsLocalOnly(reference.serverID, cachedOnly),
                      self.albumsAskedForOwnCover.insert(album).inserted else { answer(.key(known)); return nil }
            }
            // Only a definite answer counts as having asked: after a timeout, or when the view that
            // asked went away, the next visit asks again.
            let askAgain: @MainActor () -> Void = { [weak self] in
                guard known != nil, let self, self.artworkGeneration == generation else { return }
                self.albumsAskedForOwnCover.remove(album)
            }
            let readerGeneration = session.readerGeneration
            var answered = false
            let operation = reader.artworkKey(for: owner, rejecting: tried, cachedOnly: fromDevice) { [weak self, weak session] result in
                answered = true
                guard let self, session?.readerGeneration == readerGeneration,
                      self.acceptsArtwork(reference, generation: generation) else { askAgain(); answer(.missing); return }
                if case let .key(key) = result { self.rememberArtworkKey(key, for: owner) }
                if case .failed = result { askAgain() }
                answer(result)
            }
            return DulcetArtworkWait {
                if !answered { askAgain() }
                operation.cancel()
            }
        }, load: { [weak self] key, rejected, answer in
            guard let self, self.acceptsArtwork(reference, generation: generation) else { answer(.cancelled, false); return nil }
            let requested = DulcetArtworkCacheKey(serverID: reference.serverID, artworkKey: key, sizeBucket: sizeBucket)
            var excluded = rejected
            if !rejected.isEmpty {
                if let match = self.artworkMemoryCache.matchingKey(requested, allowingOtherSizes: true, accepting: Self.isSongPicture),
                   let data = self.artworkMemoryCache.data(for: match) {
                    answer(match == requested ? .loaded(data) : .loadedFromOtherSize(data, match.sizeBucket), true)
                    return nil
                }
                // Every decoded bucket for this key is a stand-in. Skip those files on disk, too.
                excluded.formUnion(self.artworkMemoryCache.cachedBuckets(for: requested))
                if excluded.count == DulcetArtworkSizeBucket.allCases.count { answer(.unavailable, false); return nil }
            }
            return self.loadCover(key, server: reference.serverID, sizeBucket: sizeBucket, localOnly: cachedOnly,
                                  excluding: excluded) { outcome in
                let actual = if case let .loadedFromOtherSize(_, bucket) = outcome { bucket } else { sizeBucket }
                let entry = DulcetArtworkCacheKey(serverID: reference.serverID, artworkKey: key, sizeBucket: actual)
                let picture = outcome.imageData != nil && self.artworkMemoryCache.image(for: entry, allowingOtherSizes: false)
                    .map(Self.isSongPicture) == true
                if !picture, outcome.imageData != nil, rejected.isEmpty {
                    self.recheckStandIn(entry, localOnly: cachedOnly)
                }
                answer(outcome, picture)
            }
        }, sleeve: { [weak self] missed, sawStandIn, answer in
            guard let self, let album = reference.albumID else { answer(nil); return nil }
            guard self.acceptsArtwork(reference, generation: generation) else { answer(.cancelled); return nil }
            return self.loadMadeCover(album: album, server: reference.serverID, sizeBucket: sizeBucket,
                                      cachedOnly: cachedOnly, missed: missed, sawStandIn: sawStandIn, completion: answer)
        }, completion: completion)
    }

    /// How long the server's "no cover" stands before it is asked again. It sends its stock image
    /// with no lifetime, and the saved copy would otherwise hide a cover added later for good.
    static let standInLifetime: Duration = .seconds(3600)

    private func recheckStandIn(_ key: DulcetArtworkCacheKey, localOnly: Bool) {
        guard let artworkFetcher = artworkFetcher as? any DulcetArtworkKeeping,
              !artworkIsLocalOnly(key.serverID, localOnly) else { return }
        let now = ContinuousClock.now
        if let checked = standInChecks[key], now - checked < Self.standInLifetime { return }
        standInChecks[key] = now
        let reference = DulcetArtworkReference(serverID: key.serverID, artworkKey: key.artworkKey)
        let generation = artworkGeneration
        _ = artworkFetcher.fetch(artworkRequest(reference, sizeBucket: key.sizeBucket, purpose: .recheck)) { [weak self] outcome in
            guard case let .loaded(data) = outcome else {
                // Not an answer: ask again in a minute rather than an hour.
                self?.standInChecks[key] = now - Self.standInLifetime + .seconds(60)
                return
            }
            Task { @MainActor [weak self] in
                let image = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: key.sizeBucket.rawValue)
                guard let self, let image, Self.isSongPicture(image),
                      self.acceptsArtwork(reference, generation: generation) else { return }
                self.artworkMemoryCache.insert(data, image: image, for: key)
                self.realPictureArrived(key, replacesStock: true)
            }
        }
    }

    /// The cover made for an album the server has none for. One is made per album and shared: every
    /// song, tile and the Lock Screen resolve to the same key and the same bytes. `missed` are the
    /// covers it stands in for.
    private func loadMadeCover(album: String, server: String, sizeBucket: DulcetArtworkSizeBucket, cachedOnly: Bool,
                               missed: Set<String>, sawStandIn: Bool,
                               completion: @escaping @MainActor (DulcetArtworkFetchOutcome?) -> Void) -> (any DulcetArtworkFetchOperation)? {
        let localOnly = artworkIsLocalOnly(server, cachedOnly)
        for key in missed { madeCoverStandsIn(forKey: key, album: album) }
        if let made = madeCovers[album], made.settled || localOnly,
           let data = artworkMemoryCache.data(for: madeKey(made.key, server: server, sizeBucket)) {
            completion(.loaded(data))
            return nil
        }
        // While the account is still connecting, a cover that simply isn't on this device yet is not
        // a missing one. Its artist's picture must not flash past either; the connection asks again.
        guard sawStandIn || !localOnly || librarySession?.isDeviceOffline == true || !reconnectReachable else {
            completion(.unavailable)
            return nil
        }
        let id = UUID()
        let job: DulcetMadeCoverJob
        if let running = madeCoverJobs.first(where: { $0.album == album && $0.localOnly == localOnly }) {
            job = running
        } else {
            job = DulcetMadeCoverJob(album: album, server: server, localOnly: localOnly)
            madeCoverJobs.append(job)
        }
        job.waiters[id] = (sizeBucket, completion)
        startMadeCovers()
        return DulcetArtworkWait { [weak self] in
            guard job.waiters.removeValue(forKey: id) != nil, job.waiters.isEmpty else { return }
            // Nobody is left to see it.
            self?.madeCoverJobs.removeAll { $0 === job }
            job.task?.cancel()
        }
    }

    /// Covers made at once. The rest wait their turn, and leave the line if their views scroll away.
    static let madeCoverLimit = 4

    private func startMadeCovers() {
        for job in madeCoverJobs where job.task == nil && madeCoversRunning < Self.madeCoverLimit {
            madeCoversRunning += 1
            let generation = artworkGeneration
            job.task = Task { @MainActor [weak self] in
                let cover = await self?.makeCover(job, generation: generation)
                await self?.deliverMadeCover(cover, job: job, generation: generation)
                self?.madeCoversRunning -= 1
                self?.startMadeCovers()
            }
        }
    }

    /// Ends every picture being fetched or made for the account as it was. Nobody is left waiting.
    private func retireArtworkWork() {
        artworkGeneration += 1
        coverLoadCoalescer.drop { _ in true }
        let jobs = madeCoverJobs
        madeCoverJobs = []
        for job in jobs {
            job.task?.cancel()
            let waiters = job.waiters
            job.waiters = [:]
            for waiter in waiters.values { waiter.answer(.cancelled) }
        }
    }

    private func madeKey(_ key: String, server: String, _ bucket: DulcetArtworkSizeBucket) -> DulcetArtworkCacheKey {
        DulcetArtworkCacheKey(serverID: server, artworkKey: key, sizeBucket: bucket, isMade: true)
    }

    private struct MadeCover { let key: String; let data: Data; let settled: Bool }

    /// Every wait below can outlive the account or the views that asked, so each is followed by
    /// `isWanted`: past that line, the current address and credentials are still this account's.
    private func makeCover(_ job: DulcetMadeCoverJob, generation: Int) async -> MadeCover? {
        let album = job.album, server = job.server
        func isWanted() -> Bool {
            !Task.isCancelled && acceptsArtwork(.init(serverID: server, artworkKey: nil), generation: generation)
        }
        func isLocalOnly() -> Bool { artworkIsLocalOnly(server, job.localOnly) }
        guard isWanted() else { return nil }
        if let made = madeCovers[album], made.settled || job.localOnly {
            // Any size in memory carries the full drawing.
            if let data = artworkMemoryCache.data(for: madeKey(made.key, server: server, .pixels1024), allowingOtherSizes: true) {
                return MadeCover(key: made.key, data: data, settled: made.settled)
            }
        }
        guard let reader = librarySession?.reader as? any DulcetArtworkMetadataReading,
              librarySession?.account?.providerInstanceID == server else { return nil }
        let words: DulcetAlbumSleeveWords? = await dulcetAnswer(ifCancelled: nil) { answer in
            let operation = reader.sleeveWords(forAlbum: .init(providerInstanceID: server, rawID: album), cachedOnly: isLocalOnly(),
                                               completion: answer)
            return { operation.cancel() }
        }
        guard isWanted(), let words else { return nil }
        let sleeve = DulcetAlbumSleeve(title: words.title, artist: words.artist)
        var photoKey: String?
        var settled = words.fromAlbum
        if let artist = words.artistID {
            let owner = DulcetArtworkOwner.artist(.init(providerInstanceID: server, rawID: artist))
            photoKey = ownerArtworkKeys[owner]
            if photoKey == nil {
                let fromDevice = isLocalOnly()
                let lookup: DulcetArtworkOwnerLookup = await dulcetAnswer(ifCancelled: .failed) { answer in
                    let operation = reader.artworkKey(for: owner, rejecting: [], cachedOnly: fromDevice, completion: answer)
                    return { operation.cancel() }
                }
                guard isWanted() else { return nil }
                switch lookup {
                case let .key(key):
                    photoKey = key
                    rememberArtworkKey(key, for: owner)
                case .missing: if fromDevice { settled = false }
                case .failed: settled = false
                }
            }
        }
        let key = sleeve.cacheKey(album: album, photo: photoKey)
        let reference = DulcetArtworkReference(serverID: server, artworkKey: key)
        var photo: Data?
        if let photoKey, artworkFetcher != nil {
            // One already printed with the photo is kept on this device, so it looks the same
            // offline after the photo itself has gone.
            if artworkFetcher is any DulcetArtworkKeeping {
                let saved = await fetch(artworkRequest(reference, sizeBucket: .pixels1024, purpose: .made)).imageData
                guard isWanted() else { return nil }
                if let saved { return MadeCover(key: key, data: saved, settled: words.fromAlbum) }
            }
            let request = artworkRequest(.init(serverID: server, artworkKey: photoKey), sizeBucket: .pixels1024,
                                         localOnly: job.localOnly, purpose: .photo)
            let outcome = await fetch(request)
            guard isWanted() else { return nil }
            photo = outcome.imageData
            switch outcome {
            case .loaded: break
            // A smaller copy prints softer; the full one is asked for when the server is back.
            case .loadedFromOtherSize: settled = false
            case .unavailable: if request.cachedOnly { settled = false }
            case .failed, .cancelled: settled = false
            }
        }
        let drawn: (data: Data?, hasPhoto: Bool) = await Task.detached(priority: .userInitiated) { [photo] in
            let image = photo.flatMap { DulcetArtworkMemoryCache.decode($0) }
                .flatMap { DulcetStockArtistImage.isStock($0) || DulcetStockAlbumImage.isStock($0) ? nil : $0 }
            return (sleeve.render(photo: image), image != nil)
        }.value
        guard isWanted(), let data = drawn.data else { return nil }
        if drawn.hasPhoto, settled { (artworkFetcher as? any DulcetArtworkKeeping)?.keepMadeCover(data, for: reference) }
        // A drawing without the photo has its own name, so the one with it is never mistaken for it.
        return MadeCover(key: drawn.hasPhoto ? key : sleeve.cacheKey(album: album, photo: nil), data: data, settled: settled)
    }

    private func deliverMadeCover(_ made: MadeCover?, job: DulcetMadeCoverJob, generation: Int) async {
        // A job that was retired, or that nobody waits for, is no longer in the list; whoever
        // retired it has answered its waiters.
        func isWanted() -> Bool { artworkGeneration == generation && madeCoverJobs.contains { $0 === job } }
        guard isWanted() else { return }
        let album = job.album, server = job.server
        var cover = made
        if made?.settled == false, let better = madeCovers[album], better.settled,
           let data = artworkMemoryCache.data(for: madeKey(better.key, server: server, .pixels1024), allowingOtherSizes: true) {
            // A reading from this device alone finished after the server's.
            cover = MadeCover(key: better.key, data: data, settled: true)
        }
        if let cover {
            // A waiter that arrives while one size decodes is picked up by the next turn.
            while let bucket = job.waiters.values.first(where: {
                artworkMemoryCache.data(for: madeKey(cover.key, server: server, $0.bucket)) == nil
            })?.bucket {
                let image = await DulcetArtworkMemoryCache.decodeOffMain(cover.data, maximumPixelSize: bucket.rawValue)
                guard isWanted() else { return }
                guard let image else { break }
                artworkMemoryCache.insert(cover.data, image: image, for: madeKey(cover.key, server: server, bucket))
            }
        }
        let previous = madeCovers[album]?.key
        if let cover { madeCovers[album] = (cover.key, cover.settled) }
        madeCoverJobs.removeAll { $0 === job }
        let waiters = job.waiters
        job.waiters = [:]
        for waiter in waiters.values { waiter.answer(cover.map { .loaded($0.data) }) }
        if let previous, let cover, previous != cover.key {
            artworkWasReplaced(.init(serverID: server, artworkKey: cover.key, albumID: album))
        }
    }

    private func madeCoverStandsIn(forKey key: String, album: String) {
        if albumsShowingMadeCover.count >= 512 && albumsShowingMadeCover[key] == nil {
            albumsShowingMadeCover.removeAll(keepingCapacity: true)
        }
        albumsShowingMadeCover[key] = album
    }

    /// A real picture has arrived for a cover that was missing: every surface drops the made one,
    /// however the picture was asked for. `replacesStock` says a stock image was handed out for it,
    /// whether or not an album's made cover was.
    private func realPictureArrived(_ key: DulcetArtworkCacheKey, replacesStock: Bool = false) {
        let album = albumsShowingMadeCover.removeValue(forKey: key.artworkKey)
        guard album != nil || replacesStock else { return }
        artworkMemoryCache.remove(artworkKey: key.artworkKey, serverID: key.serverID) { !Self.isSongPicture($0) }
        if let album { madeCovers[album] = nil }
        artworkWasReplaced(.init(serverID: key.serverID, artworkKey: key.artworkKey, albumID: album))
    }

    private func fetch(_ request: DulcetArtworkFetchRequest) async -> DulcetArtworkFetchOutcome {
        guard let artworkFetcher else { return .unavailable }
        return await dulcetAnswer(ifCancelled: .cancelled) { answer in
            let operation = artworkFetcher.fetch(request, completion: answer)
            return { operation.cancel() }
        }
    }

    private func artworkIsLocalOnly(_ server: String, _ localOnly: Bool) -> Bool {
        guard openAccount.status.isConnected else { return true }
        return localOnly || !reconnectReachable || librarySession?.isDeviceOffline == true || librarySession?.serverIsAway == true
            || rejectedArtworkServerIDs.contains(server)
    }

    private func artworkRequest(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket, localOnly: Bool = false,
                                excluding rejected: Set<DulcetArtworkSizeBucket> = [],
                                purpose: DulcetArtworkFetchRequest.Purpose = .picture) -> DulcetArtworkFetchRequest {
        let (form, status) = openAccount
        let normalizedURL = if case let .connected(account) = status { account.normalizedServerURL } else { form.serverURL }
        return DulcetArtworkFetchRequest(reference: reference, sizeBucket: sizeBucket, normalizedServerURL: normalizedURL,
            username: form.username, password: form.password, allowLocalHTTP: form.allowLocalHTTP,
            cachedOnly: artworkIsLocalOnly(reference.serverID, localOnly), excludedSizeBuckets: rejected, purpose: purpose)
    }

    private func loadCover(_ id: String, server: String, sizeBucket: DulcetArtworkSizeBucket, localOnly: Bool,
                           excluding rejected: Set<DulcetArtworkSizeBucket> = [],
                           completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void) -> (any DulcetArtworkFetchOperation)? {
        let reference = DulcetArtworkReference(serverID: server, artworkKey: id)
        let key = DulcetArtworkCacheKey(serverID: server, artworkKey: id, sizeBucket: sizeBucket)
        if rejected.isEmpty, let data = artworkMemoryCache.data(for: key) {
            completion(.loaded(data))
            return nil
        }
        guard let artworkFetcher else {
            completion(rejected.isEmpty ? artworkMemoryCache.alternate(for: key) ?? .unavailable : .unavailable)
            return nil
        }
        let requestGeneration = artworkGeneration
        let request = artworkRequest(reference, sizeBucket: sizeBucket, localOnly: localOnly, excluding: rejected)
        let loadKey = CoverLoadKey(
            generation: requestGeneration,
            serverID: server,
            artworkKey: id,
            sizeBucket: sizeBucket,
            cachedOnly: request.cachedOnly,
            excludedSizeBuckets: request.excludedSizeBuckets
        )
        if rejected.isEmpty,
           let joined = coverLoadCoalescer.joinExisting(where: { existing in
               existing.generation == loadKey.generation &&
               existing.serverID == loadKey.serverID &&
               existing.artworkKey == loadKey.artworkKey &&
               existing.cachedOnly == loadKey.cachedOnly &&
               existing.excludedSizeBuckets.isEmpty &&
               existing.sizeBucket.rawValue >= loadKey.sizeBucket.rawValue
           }, completion: { existingKey, outcome in
               if existingKey.sizeBucket != loadKey.sizeBucket,
                  case let .loaded(data) = outcome {
                   completion(.loadedFromOtherSize(data, existingKey.sizeBucket))
               } else {
                   completion(outcome)
               }
           }) {
            return joined
        }
        return coverLoadCoalescer.request(key: loadKey, waitsForGate: false, start: { [weak self] finish in
            let state = CoverLoadState()
            let operation = artworkFetcher.fetch(request) { [weak self] outcome in
                guard !state.cancelled, let self, self.acceptsArtwork(reference, generation: requestGeneration) else { return }
                let accepted: DulcetArtworkCacheKey
                switch outcome {
                case .loaded:
                    accepted = key
                case let .loadedFromOtherSize(_, bucket):
                    accepted = DulcetArtworkCacheKey(serverID: key.serverID, artworkKey: key.artworkKey, sizeBucket: bucket)
                case .unavailable, .failed:
                    finish(rejected.isEmpty ? self.artworkMemoryCache.alternate(for: key) ?? outcome : outcome)
                    return
                case .cancelled:
                    finish(.cancelled)
                    return
                }
                guard let data = outcome.imageData else { return }
                // Decoded off the main actor, then admitted and delivered only if the account is
                // still the one that asked: it may have changed while the picture was decoding.
                state.decodeTask = Task { @MainActor [weak self] in
                    let image = await DulcetArtworkMemoryCache.decodeOffMain(data,
                        maximumPixelSize: accepted.sizeBucket.rawValue)
                    guard !Task.isCancelled, !state.cancelled, let self,
                          self.acceptsArtwork(reference, generation: requestGeneration) else { return }
                    if let image {
                        self.artworkMemoryCache.insert(data, image: image, for: accepted)
                        if Self.isSongPicture(image) { self.realPictureArrived(accepted) }
                    }
                    finish(outcome)
                }
            }
            if state.cancelled {
                operation.cancel()
            } else {
                state.fetchOperation = operation
            }
            return { state.cancel() }
        }, completion: completion)
    }

    private func acceptsArtwork(_ reference: DulcetArtworkReference, generation: Int) -> Bool {
        artworkGeneration == generation && providerInstanceID == reference.serverID && accountRemovalID == nil
    }

    /// A saved account's status on a surface that reads it without connecting: saved -- unless a
    /// connection to it is running where the person is, the retry after a local-network grant,
    /// which the status goes on saying until it lands, so Connection still shows it with Cancel.
    private func savedAccountStatus(serverName: String) -> DulcetAccountConnectionStatus {
        switch currentSnapshot.accountConnection {
        case .connecting, .failed: currentSnapshot.accountConnection
        default: .saved(serverName: serverName)
        }
    }

    private func publishSavedAccountOrIdle(form: DulcetAccountConnectRequest) {
        // The form for a second server stays one: the account that is saved beside it isn't what stopped.
        if let savedServerName, !addingServer {
            publish(
                state: .accountSavedDisconnected,
                destination: .settings,
                form: form,
                status: .saved(serverName: savedServerName)
            )
        } else {
            publish(
                state: .accountConnectIdle,
                destination: .settings,
                form: form,
                status: .idle
            )
        }
    }

    private static func savedServerName(for serverURL: String) -> String {
        let trimmed = serverURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let components = URLComponents(string: trimmed),
              let host = components.host,
              !host.isEmpty else {
            return trimmed
        }
        if let port = components.port {
            return "\(host):\(port)"
        }
        return host
    }
}

private extension DulcetAccountConnectionStatus {
    /// The Connection surface's state for this status, as a submission publishes it.
    var accountPresentationState: DulcetPresentationState {
        switch self {
        case .idle: .accountConnectIdle
        case .saved: .accountSavedDisconnected
        case .connecting: .accountConnecting
        case .connected: .accountConnected
        case let .failed(failure): failure.kind.family.presentationState
        }
    }
}

private extension DulcetPresentationState {
    /// The state Connection publishes when it is opened from here: an account state stands, and any
    /// other surface's state gives way to the one the account status renders -- Connection opened
    /// from the library a connection landed on is connected, not idle.
    func accountState(rendering status: DulcetAccountConnectionStatus) -> DulcetPresentationState {
        switch self {
        case .accountConnectIdle, .accountConnectEmpty, .accountConnecting, .accountConnected,
             .accountRemoving, .accountRemovalError, .accountSavedDisconnected,
             .accountErrorInput, .accountErrorTransport, .accountErrorSecurity,
             .accountErrorProtocol, .accountErrorServer, .accountErrorAuthentication,
             .accountErrorCapability, .accountErrorPersistence:
            self
        case .emptyLibraryNoAccount, .emptyLibraryConnected, .libraryLoading, .libraryError,
             .libraryBrowse, .albumDetailMultiDisc, .artistDetail,
             .nowPlaying, .nowPlayingPreparing,
             .nowPlayingFailed, .nowPlayingUnavailable,
             .searchIdle, .searchLoading, .searchResults, .searchEmpty, .searchError,
             .tlsUntrusted, .tlsUntrustedPopulatedForm, .offlineMetadataOnly:
            status.accountPresentationState
        }
    }
}

private extension String {
    var trimmedForSearch: String {
        trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

private extension DulcetSearchResultKind {
    static let allCases: [Self] = [.track, .album, .artist]
}

private extension DulcetSearchPage {
    func consumedRowCount(for kind: DulcetSearchResultKind) -> Int {
        switch kind {
        case .track: trackConsumedRowCount
        case .album: albumConsumedRowCount
        case .artist: artistConsumedRowCount
        }
    }

    func hasMore(for kind: DulcetSearchResultKind) -> Bool {
        switch kind {
        case .track: trackHasMore
        case .album: albumHasMore
        case .artist: artistHasMore
        }
    }
}

private extension DulcetAccountErrorFamily {
    var presentationState: DulcetPresentationState {
        switch self {
        case .input: .accountErrorInput
        case .transport: .accountErrorTransport
        case .security: .accountErrorSecurity
        case .protocol: .accountErrorProtocol
        case .server: .accountErrorServer
        case .authentication: .accountErrorAuthentication
        case .capability: .accountErrorCapability
        case .persistence: .accountErrorPersistence
        }
    }
}

// MARK: - The library reader

extension DulcetAccountDataSource: DulcetLibrarySessionProviding {
    /// Whether Library and Search are drawn from the reader rather than from this source.
    var readerOwnsLibrary: Bool {
        guard let librarySession else { return false }
        return librarySession.mode != .none
    }

    static func readerAccount(
        request: DulcetAccountConnectRequest,
        normalizedServerURL: String,
        providerInstanceID: String
    ) -> DulcetLibraryReaderAccount {
        DulcetLibraryReaderAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHTTP: request.allowLocalHTTP
        )
    }

    /// The connection landed: the reader may read the server now. The saved account's reader is
    /// kept when it is the same account, so the screens keep their rows through the reconnect.
    func openConnectedReader(
        account: DulcetConnectedAccountSummary,
        request: DulcetAccountConnectRequest
    ) {
        guard let librarySession, let providerInstanceID else { return }
        restorationTrackIDs = []
        librarySession.open(
            account: Self.readerAccount(
                request: request,
                normalizedServerURL: account.normalizedServerURL,
                providerInstanceID: providerInstanceID
            ),
            mode: .connected
        )
        restoreQueueFromCommittedLibrary(providerInstanceID: providerInstanceID)
    }

    /// A queue saved before this device read its library through the reader names tracks the
    /// previous library copy holds. That copy is local and sends nothing, so it is read once
    /// per connection as a restoration catalog, and only for that.
    private func restoreQueueFromCommittedLibrary(providerInstanceID: String) {
        guard let committed = libraryBrowser as? any DulcetCommittedLibraryBrowsing else { return }
        _ = committed.browseCommitted(providerInstanceID: providerInstanceID) { [weak self] outcome in
            guard case let .loaded(_, _, albums) = outcome else { return }
            self?.restoreQueue(from: albums.flatMap(\.tracks))
        }
    }

    /// Hands tracks a screen was shown to queue restoration. The catalog is never whole in
    /// reader mode -- a screen shows a window, not the library -- so it is always `.partial`,
    /// which cannot clear a saved queue for want of a track nobody has looked at.
    func restoreQueue(from tracks: [DulcetTrack]) {
        guard currentSnapshot.accountConnection.isConnected || savedServerName != nil,
              let providerInstanceID else { return }
        let fresh = tracks.filter {
            $0.id.providerInstanceID == providerInstanceID && restorationTrackIDs.insert($0.id).inserted
        }
        guard !fresh.isEmpty else { return }
        playbackController?.restorePersistedQueue(with: fresh, catalogCoverage: .partial)
    }
}

extension DulcetAccountConnectRequest {
    /// Preserve the server-confirmed account name exactly; servers decide username identity.
    func savingConnectedAccount(_ account: DulcetConnectedAccountSummary) -> DulcetAccountConnectRequest {
        DulcetAccountConnectRequest(
            serverURL: account.normalizedServerURL.isEmpty ? serverURL : account.normalizedServerURL,
            username: account.canonicalUsername ?? username,
            password: account.passwordPrefix + password,
            allowLocalHTTP: allowLocalHTTP
        )
    }

    /// The request as saved: with the address the server was actually reached at, so the next
    /// launch opens the same cache namespace without having to reach the server first.
    func savingServerURL(_ normalizedServerURL: String) -> DulcetAccountConnectRequest {
        guard !normalizedServerURL.isEmpty else { return self }
        return DulcetAccountConnectRequest(
            serverURL: normalizedServerURL,
            username: username,
            password: password,
            allowLocalHTTP: allowLocalHTTP
        )
    }
}


extension DulcetAccountDataSource: DulcetOfflineLibraryControlling {
    public var hasStoppedDownloads: Bool {
        (downloadController as? any DulcetOfflineLibraryControlling)?.hasStoppedDownloads == true
    }
    public func retryStoppedDownloads() {
        (downloadController as? any DulcetOfflineLibraryControlling)?.retryStoppedDownloads()
        downloadStateChangeHandler?()
    }
    public var downloadsLackSpace: Bool {
        (downloadController as? any DulcetOfflineLibraryControlling)?.downloadsLackSpace == true
    }
    public var downloadsLibraryAdditions: Bool {
        (downloadController as? any DulcetOfflineLibraryControlling)?.downloadsLibraryAdditions == true
    }
    public var offlineLibraryStorage: DulcetOfflineLibraryStorage {
        (downloadController as? any DulcetOfflineLibraryControlling)?.offlineLibraryStorage ?? .init()
    }
    public func setAutomaticDownloadsEnabled(_ enabled: Bool) {
        (downloadController as? any DulcetOfflineLibraryControlling)?.setAutomaticDownloadsEnabled(enabled)
        downloadStateChangeHandler?()
    }
    public func setDownloadAtmos(_ enabled: Bool) {
        (downloadController as? any DulcetOfflineLibraryControlling)?.setDownloadAtmos(enabled)
        downloadStateChangeHandler?()
    }
    public func setAutomaticDownloadsOnCellular(_ enabled: Bool) {
        (downloadController as? any DulcetOfflineLibraryControlling)?.setAutomaticDownloadsOnCellular(enabled)
        downloadStateChangeHandler?()
    }
    public func setStreamingCacheBudgetBytes(_ bytes: Int64) {
        (downloadController as? any DulcetOfflineLibraryControlling)?.setStreamingCacheBudgetBytes(bytes)
        downloadStateChangeHandler?()
    }
    public func clearStreamingCache() {
        (downloadController as? any DulcetOfflineLibraryControlling)?.clearStreamingCache()
        downloadStateChangeHandler?()
    }
}

extension DulcetAccountDataSource: DulcetPlaylistDownloading {
    public func playlistDownload(_ playlistRawID: String) -> DulcetPlaylistDownload? {
        (downloadController as? any DulcetPlaylistDownloading)?.playlistDownload(playlistRawID)
    }
    public func downloadPlaylistNow(_ playlistRawID: String) {
        (downloadController as? any DulcetPlaylistDownloading)?.downloadPlaylistNow(playlistRawID)
    }
    public func setPlaylistDownload(_ playlistRawID: String, wanted: Bool) {
        (downloadController as? any DulcetPlaylistDownloading)?.setPlaylistDownload(playlistRawID, wanted: wanted)
        downloadStateChangeHandler?()
    }
}

/// Display-only route metadata; saved-account ownership is never replaced by these addresses.
public struct DulcetConnectionRow: Identifiable, Sendable {
    public let id: String
    public let address: String
    public let label: String?
    public let verifiedAtEnrollment: Bool
    public let removed: Bool
    public let selected: Bool
    public let checkResult: String?
    public let checkedAt: Date?
    public let localNetworkAccessDenied: Bool
    public var statusText: String {
        if checkResult == "Unavailable" && localNetworkAccessDenied { return DulcetStrings.connectionLocalNetworkBlocked }
        return switch checkResult {
        case "DifferentServer": DulcetStrings.connectionDifferentServer
        case "Unavailable": DulcetStrings.connectionUnavailable
        default: selected ? DulcetStrings.connectionCurrentHTTPS : ((verifiedAtEnrollment || checkResult == "Ready") ? DulcetStrings.connectionVerifiedHTTPS : DulcetStrings.connectionUnavailable)
        }
    }
    public init(id: String, address: String, label: String?, verifiedAtEnrollment: Bool, removed: Bool, selected: Bool,
                checkResult: String? = nil, checkedAt: Date? = nil, localNetworkAccessDenied: Bool = false) {
        self.id = id; self.address = address; self.label = label
        self.verifiedAtEnrollment = verifiedAtEnrollment; self.removed = removed; self.selected = selected
        self.checkResult = checkResult; self.checkedAt = checkedAt
        self.localNetworkAccessDenied = localNetworkAccessDenied
    }
}

/// Frozen saved-account scope for a displayed route list and every mutation from that list.
public struct DulcetConnectionOwnership: Hashable, Sendable {
    public let accountID: String
    public let anchorURL: String
    public let username: String
    public let serverIdentity: String
    public init(accountID: String, anchorURL: String, username: String, serverIdentity: String) {
        self.accountID = accountID; self.anchorURL = anchorURL
        self.username = username; self.serverIdentity = serverIdentity
    }
}

public struct DulcetConnectionsState: Sendable {
    public let ownership: DulcetConnectionOwnership
    public let routes: [DulcetConnectionRow]
    public let enrolled: Bool
    public let canUpgrade: Bool
    public let error: String?
    /// Verification uses admitted HTTPS transport, separately from the immutable saved address.
    public var verificationAddress: String? {
        guard enrolled else { return ownership.anchorURL.lowercased().hasPrefix("https://") ? ownership.anchorURL : nil }
        let admitted = routes.filter { ($0.verifiedAtEnrollment || ($0.selected && $0.checkResult == "Ready")) && !$0.removed && $0.address.lowercased().hasPrefix("https://") }
        return (admitted.first { $0.selected } ?? admitted.first)?.address
    }
    /// Runtime selection and privacy changes refresh routes without dismissing the last
    /// explicit operation's rejection. A different saved owner never inherits that error.
    public func mergingRuntimeRefresh(_ refreshed: Self) -> Self {
        guard ownership == refreshed.ownership else { return refreshed }
        return Self(ownership: refreshed.ownership, routes: refreshed.routes, enrolled: refreshed.enrolled,
                    canUpgrade: refreshed.canUpgrade, error: error ?? refreshed.error)
    }
    /// An explicit new intent acknowledges the prior error before its asynchronous result.
    public func clearingOperationError() -> Self {
        Self(ownership: ownership, routes: routes, enrolled: enrolled, canUpgrade: canUpgrade)
    }
    public init(ownership: DulcetConnectionOwnership, routes: [DulcetConnectionRow], enrolled: Bool, canUpgrade: Bool, error: String? = nil) {
        self.ownership = ownership
        self.routes = routes; self.enrolled = enrolled; self.canUpgrade = canUpgrade; self.error = error
    }
}

@MainActor
public protocol DulcetAccountConnectionsManaging: AnyObject {
    /// Read from the keychain and the database each time: for something the person does, not for drawing.
    var currentOwnership: DulcetConnectionOwnership? { get }
    /// The account it belongs to, at no cost.
    var currentAccountID: String? { get }
    func restore() -> DulcetConnectionsState?
    func observeSelection(_ changed: @escaping @MainActor () -> Void) -> (any DulcetAccountConnectOperation)?
    func enroll(ownership: DulcetConnectionOwnership, httpsURL: String?, completion: @escaping @MainActor (DulcetConnectionsState?) -> Void)
    func remove(ownership: DulcetConnectionOwnership, routeID: String) -> DulcetConnectionsState?
}

public extension DulcetAccountConnectionsManaging {
    func observeSelection(_ changed: @escaping @MainActor () -> Void) -> (any DulcetAccountConnectOperation)? { nil }
}
