import AVFoundation
import Foundation
import os
import UniformTypeIdentifiers

public struct DulcetPlaybackByteRange: Equatable, Hashable, Sendable {
    public let start: Int64
    public let endInclusive: Int64

    public init(start: Int64, endInclusive: Int64) {
        precondition(start >= 0 && endInclusive >= start)
        self.start = start
        self.endInclusive = endInclusive
    }

    public var length: Int64 { endInclusive - start + 1 }
}

public struct DulcetPlaybackResourceLoadRequest: Equatable, Sendable {
    public let range: DulcetPlaybackByteRange
    public let requiresAudioSignature: Bool

    public init(range: DulcetPlaybackByteRange, requiresAudioSignature: Bool) {
        self.range = range
        self.requiresAudioSignature = requiresAudioSignature
    }
}

public struct DulcetPlaybackContentInformation: Equatable, Sendable {
    public let contentLength: Int64
    public let supportsByteRanges: Bool
    /// The container the validated response actually is, when the validator names one. A server
    /// may ignore a legacy format hint and send the original file (spec §12.5); the engine is then
    /// told what arrived rather than what was asked for. Nil means the plan's expected container.
    public let container: DulcetAudioContainer?

    public init(contentLength: Int64, supportsByteRanges: Bool, container: DulcetAudioContainer? = nil) {
        precondition(contentLength >= 0)
        self.contentLength = contentLength
        self.supportsByteRanges = supportsByteRanges
        self.container = container
    }
}

/// The first accepted response belongs to the attempt. Publish it synchronously
/// before any byte reaches the decoder, even when the server answers with a 200.
public final class DulcetPlaybackDelivery: @unchecked Sendable {
    private let lock = NSLock()
    private var first: DulcetPlaybackContentInformation?

    public init() {}
    public var information: DulcetPlaybackContentInformation? { lock.withLock { first } }

    public func record(_ information: DulcetPlaybackContentInformation) {
        lock.withLock { if first == nil { first = information } }
    }
}

public enum DulcetPlaybackResourceLoadOutcome: Sendable {
    case loaded(data: Data, contentInformation: DulcetPlaybackContentInformation)
    case failed(error: DulcetPlaybackFailure, refreshReason: DulcetPlaybackSourceRefreshReason?)
    case cancelled
}

public protocol DulcetPlaybackResourceLoadOperation: AnyObject, Sendable {
    func cancel()
}

/// How a byte-range read of a resource that has already answered a read rides out a network
/// loss (spec §12.9): a Wi-Fi to cellular move, a lift, a dropped hotspot, or a prolonged outage.
/// The read is asked again, with the same range, after each delay in turn (repeating the last
/// fast delay through `slowAfter`, then backing off to `slowDelay`) until it answers, a network
/// change wakes it immediately, or `budget` seconds have passed since its first loss (a try under
/// way may still run to the request timeout). AVFoundation keeps playing what it has buffered
/// meanwhile, and shows a stall as buffering if the buffer runs out. Only real connectivity loss
/// is asked again: a refusal, a rejected redirect, a TLS or certificate failure, or a validation
/// failure is not, and a resource that has answered no read fails at once, as before, so a
/// server that is simply down is reported without a wait.
public struct DulcetPlaybackTransportRetryPolicy: Equatable, Sendable {
    /// Continuous outage duration after which probing backs off from 15 s to 60 s (10 minutes).
    public static let outageSlowProbeAfter: TimeInterval = 10 * 60
    /// Probe interval once a continuous outage passes ``outageSlowProbeAfter`` (60 seconds).
    public static let outageSlowProbeInterval: TimeInterval = 60
    /// Continuous outage ceiling before playback fails into its visible error (30 minutes).
    public static let outageMaximumDuration: TimeInterval = 30 * 60
    /// Bounded recovery budget for TLS and certificate failures (60 seconds).
    public static let tlsRecoveryBudget: TimeInterval = 60

    public let delays: [TimeInterval]
    public let budget: TimeInterval
    public let slowAfter: TimeInterval?
    public let slowDelay: TimeInterval?
    /// How long a read brings nothing before another goes out beside it, and before that one is made anew. What a dead
    /// spot cut off goes on only with its connection's next resend, long after the line is back, or never. The first
    /// to bring something goes on alone, and nobody hears of the others: they are no failure of the song or of the
    /// address, and a server that is only slow still answers the first.
    public let silence: TimeInterval?

    public init(
        delays: [TimeInterval],
        budget: TimeInterval,
        slowAfter: TimeInterval? = nil,
        slowDelay: TimeInterval? = nil,
        silence: TimeInterval? = nil
    ) {
        precondition(delays.allSatisfy { $0.isFinite && $0 >= 0 } && budget.isFinite && budget >= 0)
        if let slowAfter, let slowDelay {
            precondition(slowAfter.isFinite && slowAfter >= 0 && slowDelay.isFinite && slowDelay >= 0)
        }
        self.delays = delays
        self.budget = budget
        self.slowAfter = slowAfter
        self.slowDelay = slowDelay
        self.silence = silence
    }

    /// Nothing is asked again.
    public static let none = DulcetPlaybackTransportRetryPolicy(delays: [], budget: 0)
    /// What playback uses: quick at first so a handover is barely heard, 5 s probes for about two
    /// minutes, as long as most dead spots on a drive, 15 s probes through 10 minutes, 60 s probes
    /// from 10 to 30 minutes, and a hard stop at 30 minutes (while a network return or topology
    /// change wakes any waiting probe immediately).
    public static let playback = DulcetPlaybackTransportRetryPolicy(
        delays: [0.5, 1, 2, 4] + Array(repeating: 5, count: 15) + [15],
        budget: outageMaximumDuration,
        slowAfter: outageSlowProbeAfter,
        slowDelay: outageSlowProbeInterval,
        silence: 5
    )

    func delay(afterFailures failures: Int, elapsed: TimeInterval) -> TimeInterval? {
        guard failures > 0, !delays.isEmpty else { return nil }
        let baseDelay = delays[min(failures - 1, delays.count - 1)]
        let delay: TimeInterval = if let slowAfter, let slowDelay, elapsed >= slowAfter {
            max(baseDelay, slowDelay)
        } else {
            baseDelay
        }
        return elapsed + delay <= budget ? delay : nil
    }

    /// Real connectivity losses rather than refusals or TLS/certificate failures. Read from the
    /// error's own domain and code only, never its user info, which can carry the credential-bearing URL.
    static func isNetworkLoss(_ error: Error?) -> Bool {
        guard let nsError = error as NSError?, nsError.domain == NSURLErrorDomain else { return false }
        switch URLError.Code(rawValue: nsError.code) {
        case .notConnectedToInternet, .networkConnectionLost, .cannotConnectToHost,
             .cannotFindHost, .timedOut, .dnsLookupFailed:
            return true
        default:
            return false
        }
    }
}

public protocol DulcetPlaybackResourceLoading: DulcetPlaybackResource {
    func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation
    func wakeTransportRetries(topologyChanged: Bool)
    func beginPlaybackSeek()
    var receivedPlaybackBytes: UInt64 { get }
    var waitingForServerCapacity: Bool { get }
    /// Reports every range that came over the network, timed where it was read, before its bytes are
    /// handed over. Bytes this resource had already are never reported. False: it reads from no network.
    func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool
    /// A hold prevents new transfers. When the playing song runs dry it interrupts active ones too.
    func holdTransfers(_ held: Bool, interrupting: Bool)
}

/// How long one range took over the network.
public struct DulcetPlaybackTransferTiming: Equatable, Sendable {
    public let bytes: Int64
    /// From the request to the answer's head: connection, request and the server.
    public let wait: TimeInterval
    /// From the request to the last byte.
    public let total: TimeInterval

    public init(bytes: Int64, wait: TimeInterval, total: TimeInterval) {
        self.bytes = bytes
        self.wait = wait
        self.total = total
    }
}

public extension DulcetPlaybackResourceLoading {
    func wakeTransportRetries(topologyChanged: Bool) {}
    func beginPlaybackSeek() {}
    var receivedPlaybackBytes: UInt64 { 0 }
    var waitingForServerCapacity: Bool { false }
    func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool { false }
    func holdTransfers(_ held: Bool, interrupting: Bool) {}
    func holdTransfers(_ held: Bool) { holdTransfers(held, interrupting: false) }
}

/// A single captured stream may publish validated bytes before its terminal framing check.
/// The completion is terminal exactly once; a failure cannot be followed by another chunk.
public protocol DulcetProgressivePlaybackResourceLoading: DulcetPlaybackResourceLoading {
    var loadsWholeRepresentationProgressively: Bool { get }
    func setWholeRepresentationObserver(
        _ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    )
    func loadProgressively(
        _ request: DulcetPlaybackResourceLoadRequest,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation
}

public extension DulcetProgressivePlaybackResourceLoading {
    var loadsWholeRepresentationProgressively: Bool { false }
    func setWholeRepresentationObserver(
        _ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    ) {}
    func loadProgressively(
        _ request: DulcetPlaybackResourceLoadRequest,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        load(request) { outcome in
            if case let .loaded(data, information) = outcome { receive(data, information) }
            completion(outcome)
        }
    }
}

public struct DulcetPlaybackAuthorizedRequest: @unchecked Sendable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let request: URLRequest
    public let routeBaseURL: String?
    public let routeGeneration: Int64?
    public let routeAttemptGeneration: Int64?

    public init(request: URLRequest, routeBaseURL: String? = nil, routeGeneration: Int64? = nil, routeAttemptGeneration: Int64? = nil) {
        self.request = request
        self.routeBaseURL = routeBaseURL
        self.routeGeneration = routeGeneration
        self.routeAttemptGeneration = routeAttemptGeneration
    }

    public var description: String { "DulcetPlaybackAuthorizedRequest(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("authorizedRequest", "<redacted>" as Any)], displayStyle: .struct)
    }
}

/// Transport feedback is scoped to one preparation; completion precedes queue recovery.
public protocol DulcetPlaybackRouteFailureReporting: AnyObject, Sendable {
    func reportTransportFailure(routeBaseURL: String, routeGeneration: Int64, routeAttemptGeneration: Int64,
        completion: @escaping @Sendable () -> Void)
    /// Whether none of the server's addresses can be used for now, while the account may still read from it.
    var waitsForAddress: Bool { get }
}

public extension DulcetPlaybackRouteFailureReporting {
    var waitsForAddress: Bool { false }
}

public protocol DulcetPlaybackRequestAuthorizing: AnyObject, Sendable {
    func authorize(
        range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation
}

public struct DulcetPlaybackHTTPResponse: Sendable {
    public let statusCode: Int
    public let contentType: String?
    public let contentLength: Int64?
    public let retryAfter: String?
    public let acceptRanges: String?
    public let contentRange: String?
    public let body: Data

    public init(
        statusCode: Int,
        contentType: String?,
        contentLength: Int64?,
        retryAfter: String?,
        acceptRanges: String?,
        contentRange: String?,
        body: Data
    ) {
        self.statusCode = statusCode
        self.contentType = contentType
        self.contentLength = contentLength
        self.retryAfter = retryAfter
        self.acceptRanges = acceptRanges
        self.contentRange = contentRange
        self.body = body
    }
}

public enum DulcetPlaybackResponseValidation: Sendable {
    case accepted(contentInformation: DulcetPlaybackContentInformation)
    case rejected(error: DulcetPlaybackFailure, refreshReason: DulcetPlaybackSourceRefreshReason?)
}

public protocol DulcetPlaybackResponseValidating: AnyObject, Sendable {
    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation
}

/// Prefix acceptance is separate from terminal body/framing validation.
public protocol DulcetPlaybackResponsePrefixValidating: DulcetPlaybackResponseValidating {
    func validatePrefix(response: DulcetPlaybackHTTPResponse) -> DulcetPlaybackResponseValidation
}

public enum DulcetPlaybackRedirectDecision: Sendable {
    case followPreservingRequest
    case followStrippingQueryItems(Set<String>)
    case reject(DulcetPlaybackFailure)
}

public protocol DulcetPlaybackRedirectEvaluating: AnyObject, Sendable {
    func evaluate(
        sourceURL: URL,
        proposedURL: URL,
        redirectsAlreadyFollowed: Int
    ) -> DulcetPlaybackRedirectDecision
}

/// A production authorizer captures its route before dispatch; redirects cannot
/// borrow a newer selected route while this byte request is still in flight.
public protocol DulcetPlaybackScopedRedirectEvaluating: DulcetPlaybackRedirectEvaluating {
    func isCurrent(routeBaseURL: String, routeGeneration: Int64) -> Bool
    func evaluate(
        routeBaseURL: String,
        routeGeneration: Int64,
        sourceURL: URL,
        proposedURL: URL,
        redirectsAlreadyFollowed: Int
    ) -> DulcetPlaybackRedirectDecision
}

/// Performs the bytes request which the resource loader is currently satisfying.
/// Request construction and response validation remain delegated to the core-owned collaborators.
public final class DulcetURLSessionPlaybackResource: NSObject, DulcetProgressivePlaybackResourceLoading,
    @unchecked Sendable {
    private let expectedContainer: DulcetAudioContainer
    private let authorizer: any DulcetPlaybackRequestAuthorizing
    private let validator: any DulcetPlaybackResponseValidating
    private let redirectEvaluator: any DulcetPlaybackRedirectEvaluating
    private let sessionConfiguration: URLSessionConfiguration
    private let streamsWholeResponses: Bool
    private let automaticMP3: Bool
    /// Its first read.
    private let openingLength: Int64
    private var isPrefetch: Bool
    private let throughputSample: (@Sendable (Double, Int64) -> Void)?
    private let delivery: DulcetPlaybackDelivery?
    private var transferObserver: (@Sendable (DulcetPlaybackTransferTiming) -> Void)?
    private var holdsTransfers = false
    private var interruptsTransfers = false
    private var heldTransfers: [HeldTransfer] = []
    private var rangeIdentity: RangeIdentity?
    private var openingBuffer: ProgressivePlaybackBuffer?
    /// The same for an original file, whose opening read is handed out only once it is complete.
    private var openingRead: SharedOpeningRead?
    /// Pieces of a light version that were read before anybody asked for them, one behind the other.
    private var ahead: [SharedOpeningRead] = []
    private static let mostPiecesAhead = 64
    private var playbackCancelled = false
    private var openingWindowPending = true

    private struct RangeIdentity: Equatable, Sendable {
        let tag: String
        let length: Int64
    }

    /// A transfer that hasn't begun, since when, and who is to know how long that took.
    private struct HeldTransfer {
        let operation: CompositePlaybackLoadOperation
        let since: TimeInterval
        let waited: (@Sendable (TimeInterval) -> Void)?
        let start: @Sendable () -> Void
    }
    private var progressiveBuffer: ProgressivePlaybackBuffer?
    private var wholeRepresentationObserver: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    private var terminalFailure: DulcetPlaybackResourceLoadOutcome?
    private let transportRetry: DulcetPlaybackTransportRetryPolicy
    /// For a song nobody waits for: no answer may be longer than this, whatever a server makes of the range asked for.
    private let mostInOneAnswer: Int64?
    /// What a song may have at most to be brought to this device ahead of its turn.
    public static let mostAhead = Int64(PaddedFLAC.mostWhole)
    /// Whether any read of this resource has been answered: only a resource that is already
    /// playing rides out a network loss (``DulcetPlaybackTransportRetryPolicy``).
    private var hasDelivered = false
    /// Sliding-window per-range repeat guard on the monotonic clock so a looping loader or broken
    /// server cannot re-fetch the same byte range endlessly on one resource instance, while
    /// allowing legitimate user seeks.
    private var rangeRequestInstants: [DulcetPlaybackByteRange: [ContinuousClock.Instant]] = [:]
    private let monotonicNow: @Sendable () -> ContinuousClock.Instant
    private static let maxRepeatedIdenticalRangeRequestsPerWindow = 6
    private static let repeatedRangeWindow: Duration = .seconds(60)
    private static let rangeGuardLogger = Logger(subsystem: "com.legitimateapps.dulcet", category: "PlaybackResource")
    private let lock = NSLock()
    private var redirectsByTask: [Int: Int] = [:]
    private var routeBasesByTask: [Int: String] = [:]
    private var routeGenerationsByTask: [Int: Int64] = [:]
    /// Per task: the body received so far and what to do when the task completes. A delegate
    /// task rather than a completion-handler one, because a completion handler is given no data
    /// when the task ends in an error, so a body cut short could not reach the validator.
    private var transfersByTask: [Int: PlaybackTransfer] = [:]
    private var playbackPaused = false
    private var activeRetries: [UUID: RetryingPlaybackLoadOperation] = [:]
    private var initializedSession: URLSession?
    private static let retryAttemptTimeout: TimeInterval = 15

    private func sessionForLoading() -> URLSession {
        lock.lock()
        defer { lock.unlock() }
        if let initializedSession { return initializedSession }
        let configuration = sessionConfiguration
        DulcetMediaTransport.requireCompleteHTTPBodies(in: configuration)
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        let session = URLSession(
            configuration: configuration,
            delegate: PlaybackSessionDelegate(owner: self),
            delegateQueue: nil
        )
        initializedSession = session
        return session
    }

    public init(
        expectedContainer: DulcetAudioContainer,
        authorizer: any DulcetPlaybackRequestAuthorizing,
        validator: any DulcetPlaybackResponseValidating,
        redirectEvaluator: any DulcetPlaybackRedirectEvaluating,
        sessionConfiguration: URLSessionConfiguration = .ephemeral,
        streamsWholeResponses: Bool = false,
        automaticMP3: Bool = false,
        openingLength: Int64 = 32 * 1024,
        isPrefetch: Bool = false,
        throughputSample: (@Sendable (Double, Int64) -> Void)? = nil,
        delivery: DulcetPlaybackDelivery? = nil,
        transportRetry: DulcetPlaybackTransportRetryPolicy = .none,
        mostInOneAnswer: Int64? = nil,
        monotonicNow: @escaping @Sendable () -> ContinuousClock.Instant = { ContinuousClock.now }
    ) {
        self.expectedContainer = expectedContainer
        self.authorizer = authorizer
        self.validator = validator
        self.redirectEvaluator = redirectEvaluator
        self.sessionConfiguration = sessionConfiguration
        self.streamsWholeResponses = streamsWholeResponses
        self.automaticMP3 = automaticMP3
        self.openingLength = openingLength
        self.isPrefetch = isPrefetch
        self.throughputSample = throughputSample
        self.delivery = delivery
        self.transportRetry = transportRetry
        self.mostInOneAnswer = mostInOneAnswer
        self.monotonicNow = monotonicNow
        super.init()
    }

    public override var description: String { "DulcetURLSessionPlaybackResource(<redacted>)" }

    public func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        load(request, progressive: nil) { [weak self] outcome, _ in
            self?.noteDelivery(outcome)
            completion(outcome)
        }
    }

    private func noteDelivery(_ outcome: DulcetPlaybackResourceLoadOutcome) {
        if case .loaded = outcome { lock.withLock { hasDelivered = true } }
    }

    /// Asked last before kept or shared bytes go out: how this resource already ended, or nil, and
    /// then it has delivered.
    private func claimDelivery() -> DulcetPlaybackResourceLoadOutcome? {
        lock.withLock {
            if let terminalFailure { return terminalFailure }
            hasDelivered = true
            return nil
        }
    }

    /// A transfer spanning a pause or route change is not a speed observation.
    public func discardMeasurementWindows() {
        lock.withLock {
            for key in Array(transfersByTask.keys) {
                transfersByTask[key]?.measuresSpeed = false
                transfersByTask[key]?.isTimed = false
            }
        }
    }

    public func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool {
        lock.withLock { transferObserver = observer }
        return true
    }

    public func holdTransfers(_ held: Bool, interrupting: Bool) {
        var interrupted: [URLSessionTask] = []
        let released = lock.withLock { () -> [HeldTransfer] in
            holdsTransfers = held
            interruptsTransfers = held && interrupting
            if interruptsTransfers {
                for id in Array(transfersByTask.keys) {
                    if let task = transfersByTask[id]?.interrupt() { interrupted.append(task) }
                }
            }
            guard !held else { return [] }
            defer { heldTransfers.removeAll() }
            return heldTransfers
        }
        for task in interrupted { task.cancel() }
        guard !released.isEmpty else { return }
        let now = ProcessInfo.processInfo.systemUptime
        // Not on the caller's queue: starting one can call back into the player. Each looks again whether
        // it may start, for the next hold can come before its turn.
        DispatchQueue.global(qos: .userInitiated).async {
            for transfer in released where transfer.operation.resumes() {
                transfer.waited?(now - transfer.since)
                transfer.start()
            }
        }
    }

    /// The one place every transfer passes: the player's reads, those a reader inside the resource makes
    /// of its own accord, and the repetition of a lost one. True: `start` runs when the hold is over.
    private func holds(_ operation: CompositePlaybackLoadOperation, waited: (@Sendable (TimeInterval) -> Void)?,
                       cancellation: @escaping @Sendable () -> Void, start: @escaping @Sendable () -> Void) -> Bool {
        let now = ProcessInfo.processInfo.systemUptime
        return lock.withLock {
            // A change of the network ends it, too, and asks again.
            guard holdsTransfers, !playbackCancelled, operation.waits({
                waited?(ProcessInfo.processInfo.systemUptime - now)
                cancellation()
            }) else { return false }
            heldTransfers.append(HeldTransfer(operation: operation, since: now, waited: waited, start: start))
            return true
        }
    }

    public func promoteFromPrefetch() {
        let session = lock.withLock {
            isPrefetch = false
            return initializedSession
        }
        session?.getAllTasks { tasks in
            for task in tasks { task.priority = URLSessionTask.defaultPriority }
        }
    }

    public func setPlaybackPaused(_ paused: Bool) {
        lock.withLock {
            playbackPaused = paused
            for operation in activeRetries.values { operation.setPlaybackPaused(paused) }
        }
    }

    /// Retire the transfer itself, including a shared FLAC header read that
    /// survives cancellation of individual AVFoundation subscribers.
    public func cancelPlayback() {
        lock.lock()
        playbackCancelled = true
        terminalFailure = .cancelled
        let retries = Array(activeRetries.values)
        let session = initializedSession
        let held = heldTransfers
        heldTransfers.removeAll()
        lock.unlock()
        held.forEach { $0.operation.cancel() }
        retries.forEach { $0.cancel() }
        // Authorizations can still be returning on another queue. Keep the session
        // valid for racing task creation, then fence resume below.
        session?.getAllTasks { $0.forEach { $0.cancel() } }
    }

    /// Something of it is on its way.
    public var isReading: Bool { lock.withLock { !transfersByTask.isEmpty } }

    /// The song will go on in this light version from about `offset`, once the original has run dry (spec §12.5). Its
    /// beginning and what follows that place are read now, until its turn comes, and whoever asks then gets them from
    /// here. `ended`: a read failed for good.
    public func readAhead(from offset: Int64, ended: @escaping @Sendable () -> Void) {
        guard automaticMP3 else { return }
        _ = loadProgressively(.init(range: .init(start: 0, endInclusive: 1), requiresAudioSignature: true),
                              receive: { _, _ in }) { [weak self] outcome in
            guard case let .loaded(_, information) = outcome else { return ended() }
            guard let self else { return }
            readPieceAhead(from: max(offset, openingLength), of: information.contentLength, ended: ended)
        }
    }

    private func readPieceAhead(from start: Int64, of length: Int64, ended: @escaping @Sendable () -> Void) {
        guard start < length else { return }
        let request = Self.boundedMP3Request(.init(range: .init(start: start, endInclusive: length - 1),
                                                   requiresAudioSignature: false))
        let piece = SharedOpeningRead(range: request.range) { [weak self] in
            guard let self else { return .cancelled }
            return claimDelivery()
        }
        guard lock.withLock({
            guard isPrefetch, !playbackCancelled, ahead.count < Self.mostPiecesAhead else { return false }
            ahead.append(piece)
            return true
        }) else { return }
        _ = piece.subscribe { [weak self] outcome in
            guard case .loaded = outcome else { return ended() }
            self?.readPieceAhead(from: request.range.endInclusive + 1, of: length, ended: ended)
        }
        piece.install(load(request, progressive: nil) { piece.finish($0, admitted: $1) })
    }

    /// What was read ahead from there on, or is being read. Nil: ask the server.
    private func loadFromAhead(
        _ range: DulcetPlaybackByteRange,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> (any DulcetPlaybackResourceLoadOperation)? {
        guard let piece = lock.withLock({
            ahead.first { $0.range.start <= range.start && range.start <= $0.range.endInclusive }
        }) else { return nil }
        return piece.subscribe { outcome in
            guard case let .loaded(data, information) = outcome else { return completion(outcome) }
            let part = Data(data.dropFirst(Int(range.start - piece.range.start)).prefix(Int(range.length)))
            receive(part, information)
            completion(.loaded(data: part, contentInformation: information))
        }
    }

    public var loadsWholeRepresentationProgressively: Bool { streamsWholeResponses }

    public func setWholeRepresentationObserver(
        _ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    ) {
        lock.lock()
        wholeRepresentationObserver = observer
        let buffer = progressiveBuffer
        lock.unlock()
        buffer?.setWholeRepresentationObserver(observer)
    }

    public func loadProgressively(
        _ request: DulcetPlaybackResourceLoadRequest,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        // AVFoundation asks for two bytes first. Keep the validated opening range so
        // the next request from zero consumes those same bytes without another trip.
        if automaticMP3, let head = lock.withLock({ openingBuffer }), request.range.start == 0 {
            return head.subscribe(request, receive: receive, completion: completion)
        }
        if let operation = loadFromAhead(request.range, receive: receive, completion: completion) { return operation }
        if !streamsWholeResponses, request.range.start == 0, request.requiresAudioSignature {
            return loadOpening(request) { outcome in
                if case let .loaded(data, information) = outcome { receive(data, information) }
                completion(outcome)
            }
        }
        let ranged = lock.withLock { rangeIdentity != nil }
        let request = automaticMP3 ? Self.boundedMP3Request(request) : request
        guard streamsWholeResponses, !ranged, let prefixValidator = validator as? any DulcetPlaybackResponsePrefixValidating else {
            return load(request) { outcome in
                if case let .loaded(data, information) = outcome { receive(data, information) }
                completion(outcome)
            }
        }
        lock.lock()
        let startsTransfer = progressiveBuffer == nil
        let buffer = progressiveBuffer ?? ProgressivePlaybackBuffer(
            start: request.range.start,
            validatePrefix: { [weak self] response in
                let verdict = prefixValidator.validatePrefix(response: response)
                if case .accepted = verdict, self?.automaticMP3 == true {
                    return .rejected(error: .undecodable, refreshReason: nil)
                }
                return verdict
            },
            wholeRepresentationObserver: wholeRepresentationObserver
        )
        progressiveBuffer = buffer
        lock.unlock()
        let subscription = buffer.subscribe(request, receive: receive, completion: completion)
        if startsTransfer {
            let probe = request.requiresAudioSignature && request.range.start == 0
                ? DulcetPlaybackResourceLoadRequest(range: .init(start: 0,
                    endInclusive: automaticMP3 ? openingLength - 1 :
                        max(request.range.endInclusive, DulcetAVAssetResourceLoaderDelegate.initialChunkLength - 1)),
                    requiresAudioSignature: true) : request
            let primary = load(probe, progressive: buffer) { [weak self] outcome, _ in
                self?.noteDelivery(outcome)
                buffer.finish(outcome)
            }
            buffer.install(primary)
        }
        return subscription
    }

    /// One read of an original file's opening range for everyone who asks for it. Whoever asks while
    /// it is still running joins it. Nothing is handed out before the validator accepted the bytes, or
    /// once the route they came from is no longer admitted or this resource has ended.
    private func loadOpening(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        while true {
            let (opening, starts) = lock.withLock { () -> (SharedOpeningRead, Bool) in
                if let openingRead, openingRead.range == request.range { return (openingRead, false) }
                let opening = SharedOpeningRead(range: request.range) { [weak self] in
                    guard let self else { return .cancelled }
                    return self.claimDelivery()
                }
                openingRead = opening
                return (opening, true)
            }
            // A read that failed, was given up or lost its route answers nobody new. The next one
            // asks the server, with an authorization of its own.
            guard let subscription = opening.subscribe(completion) else {
                lock.withLock { if openingRead === opening { openingRead = nil } }
                continue
            }
            if starts {
                opening.install(load(request, progressive: nil) { opening.finish($0, admitted: $1) })
            }
            return subscription
        }
    }

    static func boundedMP3Request(_ request: DulcetPlaybackResourceLoadRequest) -> DulcetPlaybackResourceLoadRequest {
        let start = request.range.start
        let limit: Int64 = start == 0 ? 32 * 1024 : 64 * 1024
        return .init(range: .init(start: start, endInclusive: start + (min(limit, request.range.length) - 1)),
                     requiresAudioSignature: request.requiresAudioSignature)
    }

    private func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        progressive: ProgressivePlaybackBuffer?,
        completion resultHandler: @escaping PlaybackLoadCompletion
    ) -> any DulcetPlaybackResourceLoadOperation {
        lock.lock()
        let refused = terminalFailure
        var repeatedLimitExceeded = false
        var repeatedCount = 0
        if refused == nil {
            let now = monotonicNow()
            var recent = (rangeRequestInstants[request.range] ?? []).filter {
                $0.duration(to: now) <= Self.repeatedRangeWindow
            }
            recent.append(now)
            rangeRequestInstants[request.range] = recent
            if recent.count > Self.maxRepeatedIdenticalRangeRequestsPerWindow {
                let failure: DulcetPlaybackResourceLoadOutcome = .failed(error: .protocolViolation, refreshReason: nil)
                terminalFailure = failure
                repeatedLimitExceeded = true
                repeatedCount = recent.count
            }
        }
        lock.unlock()
        if let refused {
            resultHandler(refused, nil)
            return CompositePlaybackLoadOperation()
        }
        if repeatedLimitExceeded {
            Self.rangeGuardLogger.warning(
                "Playback byte-range repeat cap reached (range=\(request.range.start)...\(request.range.endInclusive), count=\(repeatedCount))"
            )
            resultHandler(.failed(error: .protocolViolation, refreshReason: nil), nil)
            return CompositePlaybackLoadOperation()
        }
        // A whole progressive representation cannot be asked for again from where it broke; the
        // engine owns that next attempt (a new remainder at the confirmed position).
        guard transportRetry.budget > 0 else {
            return loadOnce(request, progressive: progressive, networkLoss: nil, completion: resultHandler)
        }
        let retryID = UUID()
        let retrying = RetryingPlaybackLoadOperation(
            budget: transportRetry.budget,
            onStall: { [weak self, isProgressive = progressive != nil] retrying in
                guard !isProgressive else { return }
                _ = self?.checkForSilence(request, progressive: nil, retrying: retrying, silence: 1)
            },
            onFinish: { [weak self] in
                guard let self else { return }
                self.lock.lock()
                self.activeRetries.removeValue(forKey: retryID)
                self.lock.unlock()
            },
            completion: resultHandler
        )
        lock.lock()
        retrying.setPlaybackPaused(playbackPaused)
        activeRetries[retryID] = retrying
        lock.unlock()
        attempt(request, progressive: progressive, retrying: retrying)
        if progressive == nil || automaticMP3, let silence = transportRetry.silence {
            retrying.watch(after: silence) { [weak self, weak retrying] in
                guard let self, let retrying else { return nil }
                return checkForSilence(request, progressive: progressive, retrying: retrying, silence: silence)
            }
        }
        return retrying
    }

    private func checkForSilence(_ request: DulcetPlaybackResourceLoadRequest, progressive: ProgressivePlaybackBuffer?,
                                 retrying: RetryingPlaybackLoadOperation, silence: TimeInterval) -> TimeInterval? {
        let asks = lock.withLock { !holdsTransfers && !playbackPaused }
        guard let look = retrying.look(for: silence, asks: asks) else { return nil }
        if let beside = look.beside {
            Self.rangeGuardLogger.notice("Playback byte-range read is silent; asking beside it")
            var prefix = retrying.currentPrefix
            if progressive == nil, !request.requiresAudioSignature, let task = retrying.currentTaskIdentifier {
                prefix = receivedPrefix(for: task, matching: request.range, after: prefix)
            }
            ask(request, progressive: progressive, retrying: retrying, generation: beside, isRetryAttempt: true, prefix: prefix)
        }
        return look.wait
    }

    private func receivedPrefix(
        for taskIdentifier: Int, matching range: DulcetPlaybackByteRange, after prefix: PlaybackPrefix?
    ) -> PlaybackPrefix? {
        lock.withLock {
            guard let transfer = transfersByTask[taskIdentifier] else { return prefix }
            if Self.originalChanged(after: prefix, response: transfer.response) { return nil }
            let remaining = DulcetPlaybackByteRange(start: range.start + Int64(prefix?.data.count ?? 0), endInclusive: range.endInclusive)
            return self.prefix(transfer.body, response: transfer.response, matching: remaining, after: prefix) ?? prefix
        }
    }

    private static func originalChanged(after prefix: PlaybackPrefix?, response: URLResponse?) -> Bool {
        guard let prefix, prefix.tag == nil, let http = response as? HTTPURLResponse, http.statusCode == 206,
              strongTag(http) == nil else { return false }
        if let previous = prefix.weakTag, let current = weakTag(http), previous != current { return true }
        // With neither validator on either piece, originals still resume by range and total length alone.
        return prefix.lastModified != http.value(forHTTPHeaderField: "Last-Modified")
    }

    private func prefix(
        _ body: Data, response: URLResponse?, matching range: DulcetPlaybackByteRange, after previous: PlaybackPrefix?
    ) -> PlaybackPrefix? {
        guard let http = response as? HTTPURLResponse, http.statusCode == 206,
              let total = Self.resourceTotalLength(in: http),
              let contentRange = http.value(forHTTPHeaderField: "Content-Range"),
              contentRange.lowercased().hasPrefix("bytes \(range.start)-"),
              !body.isEmpty, Int64(body.count) < min(range.length, total - range.start) else { return nil }
        let type = http.value(forHTTPHeaderField: "Content-Type")?.lowercased() ?? ""
        guard !type.contains("json") && !type.contains("xml") && !type.hasPrefix("text/") else { return nil }
        let tag = Self.strongTag(http)
        if automaticMP3 || streamsWholeResponses, tag == nil { return nil }
        if let previous, previous.totalLength != total || previous.tag != tag { return nil }
        return ((previous?.data ?? Data()) + body, total, tag, Self.weakTag(http) ?? previous?.weakTag,
                http.value(forHTTPHeaderField: "Last-Modified"))
    }

    private var receivedBytes: UInt64 = 0
    public var receivedPlaybackBytes: UInt64 { lock.withLock { receivedBytes } }

    public var waitingForServerCapacity: Bool {
        let operations = lock.withLock { Array(activeRetries.values) }
        return operations.contains { $0.waitingForServerCapacity }
    }

    public func beginPlaybackSeek() {
        lock.withLock { rangeRequestInstants.removeAll() }
    }

    /// A new path restarts reads still waiting for their first byte. A stalled range read
    /// keeps its beginning and asks for the rest beside it.
    public func wakeTransportRetries(topologyChanged: Bool) {
        if topologyChanged { discardMeasurementWindows() }
        lock.lock()
        let operations = Array(activeRetries.values)
        let session = initializedSession
        lock.unlock()
        guard !operations.isEmpty else { return }
        Self.rangeGuardLogger.notice(
            "Playback resource waking \(operations.count, privacy: .public) retries topologyChanged=\(topologyChanged, privacy: .public)"
        )
        if topologyChanged {
            session?.flush {}
        }
        for operation in operations {
            operation.wake(cancelInFlight: topologyChanged)
        }
    }

    /// One read of `request` inside `retrying`. A network loss of a resource that has delivered
    /// before is asked again after the policy's next delay, through a fresh authorization -- so a
    /// route that changed meanwhile is the one asked -- and with the same range.
    private func attempt(_ request: DulcetPlaybackResourceLoadRequest, progressive: ProgressivePlaybackBuffer?,
                         retrying: RetryingPlaybackLoadOperation) {
        guard let (generation, isRetryAttempt) = retrying.beginAttempt(restart: { [weak self, weak retrying] in
            guard let retrying else { return }
            guard let self else { retrying.finish(.cancelled); return }
            self.attempt(request, progressive: progressive, retrying: retrying)
        }) else { return }
        ask(request, progressive: progressive, retrying: retrying, generation: generation, isRetryAttempt: isRetryAttempt,
            prefix: retrying.currentPrefix)
    }

    private func ask(_ request: DulcetPlaybackResourceLoadRequest, progressive: ProgressivePlaybackBuffer?,
                     retrying: RetryingPlaybackLoadOperation, generation: UInt64, isRetryAttempt: Bool,
                     prefix: PlaybackPrefix?) {
        let wireRequest = prefix.map {
            DulcetPlaybackResourceLoadRequest(
                range: .init(start: request.range.start + Int64($0.data.count), endInclusive: request.range.endInclusive),
                requiresAudioSignature: false
            )
        } ?? request
        let inner = loadOnce(
            wireRequest,
            progressive: progressive,
            prefix: prefix,
            busy: PlaybackCapacity(owner: retrying, generation: generation),
            isRetryAttempt: isRetryAttempt,
            isCurrent: { [weak retrying] in retrying?.isCurrent(generation: generation) == true },
            onProgress: { [weak retrying] receivedBytes in
                retrying?.noteProgress(generation: generation, receivedBytes: receivedBytes)
            },
            waited: { [weak retrying] in retrying?.excuse($0) },
            networkLoss: { [weak self, weak retrying] received in
                guard let self, let retrying else { return true }
                switch retrying.nextDelay(self.transportRetry, generation: generation, prefix: received) {
                case .superseded:
                    // Cancelled or superseded by a topology wake: treat as handled so an older
                    // attempt cannot set `terminalFailure` and retire the resource.
                    return true
                case .budgetExhausted:
                    return false
                case let .retry(delay):
                    Self.rangeGuardLogger.notice(
                        "Playback byte-range network loss; retrying in \(delay, privacy: .public)s"
                    )
                    let scheduled = retrying.schedule(after: delay, generation: generation) { [weak self, weak retrying] in
                        guard let retrying else { return }
                        guard let self else { retrying.finish(.cancelled); return }
                        self.attempt(request, progressive: progressive, retrying: retrying)
                    }
                    // `schedule` refuses only when cancelled or superseded in the window after
                    // `nextDelay`; returning `true` keeps it from setting `terminalFailure`.
                    if !scheduled && retrying.isCurrent(generation: generation) {
                        retrying.finish(.cancelled)
                    }
                    return true
                }
            },
            completion: { [weak retrying] outcome, admitted in
                retrying?.completeAttempt(outcome, admitted: admitted, generation: generation)
            }
        )
        retrying.install(inner, generation: generation)
    }

    private static func join(_ prefix: PlaybackPrefix, to outcome: DulcetPlaybackResourceLoadOutcome)
        -> DulcetPlaybackResourceLoadOutcome {
        guard case let .loaded(tail, information) = outcome else { return outcome }
        return information.contentLength == prefix.totalLength
            ? .loaded(data: prefix.data + tail, contentInformation: information)
            : .failed(error: .transport, refreshReason: nil)
    }

    private func loadOnce(
        _ request: DulcetPlaybackResourceLoadRequest,
        progressive: ProgressivePlaybackBuffer?,
        prefix: PlaybackPrefix? = nil,
        busy: PlaybackCapacity? = nil,
        isRetryAttempt: Bool = false,
        isCurrent: @escaping @Sendable () -> Bool = { true },
        onProgress: (@Sendable (Bool) -> Void)? = nil,
        waited: (@Sendable (TimeInterval) -> Void)? = nil,
        networkLoss: (@Sendable (PlaybackPrefix?) -> Bool)?,
        completion resultHandler: @escaping PlaybackLoadCompletion
    ) -> any DulcetPlaybackResourceLoadOperation {
        let operation = CompositePlaybackLoadOperation()
        operation.prefix = prefix
        // Only the attempt that is still wanted ends the resource, and the first end stands: one that was
        // given up or replaced meanwhile must not fail what came after it. This lock comes before an
        // operation's own.
        let retire: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { [weak self, weak operation] failure in
            guard let self else { return }
            lock.withLock {
                if terminalFailure == nil, operation?.isCancelled == false, isCurrent() { terminalFailure = failure }
            }
        }
        let settle: PlaybackLoadCompletion = { [weak operation] outcome, admitted in
            let resolved = operation?.prefix.map { Self.join($0, to: outcome) } ?? outcome
            if case .failed = resolved { retire(resolved) }
            resultHandler(resolved, admitted)
        }
        let completion: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { settle($0, nil) }
        lock.lock()
        let refused = terminalFailure
        lock.unlock()
        if let refused { completion(refused); return operation }
        begin(request, progressive: progressive, busy: busy, isRetryAttempt: isRetryAttempt, isCurrent: isCurrent, onProgress: onProgress,
              waited: waited, networkLoss: networkLoss, operation: operation, retire: retire, settle: settle)
        return operation
    }

    /// Authorizes a transfer and starts it, or leaves it for the end of a hold. It is authorized anew after
    /// one, so it is of the route that is current then.
    private func begin(
        _ request: DulcetPlaybackResourceLoadRequest,
        progressive: ProgressivePlaybackBuffer?,
        busy: PlaybackCapacity?,
        isRetryAttempt: Bool,
        skipIfRange: Bool = false,
        isCurrent: @escaping @Sendable () -> Bool,
        onProgress: (@Sendable (Bool) -> Void)?,
        waited: (@Sendable (TimeInterval) -> Void)?,
        networkLoss: (@Sendable (PlaybackPrefix?) -> Bool)?,
        operation: CompositePlaybackLoadOperation,
        retire: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void,
        settle: @escaping PlaybackLoadCompletion
    ) {
        let completion: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { settle($0, nil) }
        let cancellation: @Sendable () -> Void = { completion(.cancelled) }
        let again: @Sendable () -> Void = { [weak self, weak operation] in
            guard let self, let operation else { completion(.cancelled); return }
            begin(request, progressive: progressive, busy: busy, isRetryAttempt: isRetryAttempt, skipIfRange: skipIfRange,
                  isCurrent: isCurrent, onProgress: onProgress, waited: waited, networkLoss: networkLoss,
                  operation: operation, retire: retire, settle: settle)
        }
        guard !holds(operation, waited: waited, cancellation: cancellation, start: again) else { return }
        guard !operation.isCancelled, !lock.withLock({ playbackCancelled }) else { completion(.cancelled); return }
        if busy?.deferIfBusy(again) == true { return }
        operation.install(authorization: authorizer.authorize(range: request.range) { [weak self, weak operation] result in
            guard let self, let operation, !operation.isCancelled else {
                completion(.cancelled)
                return
            }
            // An authorization takes a while, and the hold may have come meanwhile.
            guard !holds(operation, waited: waited, cancellation: cancellation, start: again) else { return }
            if busy?.deferIfBusy(again) == true { return }
            switch result {
            case let .failure(error):
                // The server's only address rests after a failure, or doesn't answer yet: still the same outage.
                if error == .transport, progressive == nil, self.lock.withLock({ self.hasDelivered }),
                   (self.authorizer as? any DulcetPlaybackRouteFailureReporting)?.waitsForAddress == true,
                   networkLoss?(operation.prefix) == true { return }
                completion(.failed(error: error, refreshReason: nil))
            case let .success(authorized):
                let failTransport: @Sendable (DulcetPlaybackFailure, Error?) -> Void = { [weak self, weak operation] failure, error in
                    guard let operation, !operation.isCancelled else { completion(.cancelled); return }
                    if isCurrent() { progressive?.retire() }
                    // A network loss of a resource already playing is asked again by its owner
                    // (``DulcetPlaybackTransportRetryPolicy``) once the route has heard of it, and
                    // nothing is retired: the same bytes are read again, from whichever admitted
                    // route is current then.
                    let ridesOut = progressive == nil && networkLoss != nil && DulcetPlaybackTransportRetryPolicy.isNetworkLoss(error) &&
                        self.map { resource in resource.lock.withLock { resource.hasDelivered } } == true
                    // Otherwise retire authorization before route failure feedback can select
                    // another base. The engine owns the next attempt, including its Range or time
                    // offset.
                    if !ridesOut { retire(.failed(error: failure, refreshReason: nil)) }
                    let finish: @Sendable () -> Void = { [weak operation] in
                        guard let operation, !operation.isCancelled else { completion(.cancelled); return }
                        if ridesOut, networkLoss?(operation.prefix) == true { return }
                        completion(.failed(error: failure, refreshReason: nil))
                    }
                    if isCurrent(), (failure == .transport || failure == .tlsUntrusted),
                       let reporter = self?.authorizer as? any DulcetPlaybackRouteFailureReporting,
                       let base = authorized.routeBaseURL, let generation = authorized.routeGeneration,
                       let attempt = authorized.routeAttemptGeneration, attempt >= 0 {
                        reporter.reportTransportFailure(routeBaseURL: base, routeGeneration: generation,
                            routeAttemptGeneration: attempt, completion: finish)
                    } else { finish() }
                }
                if let base = authorized.routeBaseURL, let routeGeneration = authorized.routeGeneration,
                    let scoped = self.redirectEvaluator as? any DulcetPlaybackScopedRedirectEvaluating,
                    !scoped.isCurrent(routeBaseURL: base, routeGeneration: routeGeneration) {
                    completion(.failed(error: .transport, refreshReason: nil))
                    return
                }
                let admitted: PlaybackAuthority = { [weak self] in
                    guard let self else { return false }
                    if let base = authorized.routeBaseURL, let generation = authorized.routeGeneration,
                       let scoped = self.redirectEvaluator as? any DulcetPlaybackScopedRedirectEvaluating {
                        return scoped.isCurrent(routeBaseURL: base, routeGeneration: generation)
                    }
                    return true
                }
                progressive?.setAuthority(admitted)
                guard !self.lock.withLock({ self.playbackCancelled }) else { completion(.cancelled); return }
                var mediaRequest = authorized.request
                let sentRangeIdentity = skipIfRange ? nil : self.lock.withLock { self.rangeIdentity }
                if let tag = sentRangeIdentity?.tag {
                    mediaRequest.setValue(tag, forHTTPHeaderField: "If-Range")
                }
                let abortWhole = !self.automaticMP3 && self.streamsWholeResponses && sentRangeIdentity != nil
                let prefetch = self.lock.withLock { self.isPrefetch }
                if prefetch { mediaRequest.setValue("prefetch", forHTTPHeaderField: "Purpose") }
                if isRetryAttempt {
                    mediaRequest.timeoutInterval = min(mediaRequest.timeoutInterval, Self.retryAttemptTimeout)
                }
                mediaRequest.allowsCellularAccess = mediaRequest.allowsCellularAccess && self.sessionConfiguration.allowsCellularAccess
                mediaRequest.allowsExpensiveNetworkAccess = mediaRequest.allowsExpensiveNetworkAccess && self.sessionConfiguration.allowsExpensiveNetworkAccess
                mediaRequest.allowsConstrainedNetworkAccess = mediaRequest.allowsConstrainedNetworkAccess && self.sessionConfiguration.allowsConstrainedNetworkAccess
                let task = self.sessionForLoading().dataTask(with: mediaRequest)
                if prefetch { task.priority = URLSessionTask.lowPriority }
                let read = UUID()
                self.setTaskCompletion(taskIdentifier: task.taskIdentifier, prefetch: prefetch, abortWholeResponse: abortWhole, receive: progressive.map { buffer in
                    { @Sendable data, response in
                        if isCurrent() { buffer.append(data, response: response, of: read) }
                    }
                }, bodySnapshot: progressive.map { buffer in
                    { @Sendable in buffer.snapshot() }
                }, progress: onProgress, cancellation: {
                    completion(.cancelled)
                }) { [weak self, weak operation] data, response, error, took in
                    guard let self, let operation else {
                        completion(.cancelled)
                        return
                    }
                    self.clearRedirectCount(taskIdentifier: operation.taskIdentifier)
                    guard !operation.isCancelled, !self.lock.withLock({ self.playbackCancelled }) else {
                        completion(.cancelled)
                        return
                    }
                    if Self.originalChanged(after: operation.prefix, response: response) {
                        if networkLoss?(nil) != true { completion(.failed(error: .transport, refreshReason: nil)) }
                        return
                    }
                    if error != nil, progressive == nil, !request.requiresAudioSignature,
                       let received = self.prefix(data, response: response, matching: request.range, after: operation.prefix) {
                        operation.prefix = received
                        if error is PlaybackTransfer.Interruption {
                            let tail = DulcetPlaybackResourceLoadRequest(range: .init(
                                start: request.range.start + Int64(data.count), endInclusive: request.range.endInclusive),
                                requiresAudioSignature: false)
                            self.begin(tail, progressive: nil, busy: busy, isRetryAttempt: isRetryAttempt,
                                       skipIfRange: skipIfRange, isCurrent: isCurrent, onProgress: onProgress,
                                       waited: waited, networkLoss: networkLoss, operation: operation, retire: retire, settle: settle)
                            return
                        }
                    }
                    let http = response as? HTTPURLResponse
                    let unavailableWait = http?.statusCode == 503
                        ? TimeInterval.parsedRetryAfter(http?.value(forHTTPHeaderField: "Retry-After"), now: Date()) : nil
                    let semanticRefusal = unavailableWait != nil || http.map { [401, 403, 429].contains($0.statusCode) } == true
                    if error is PlaybackTransfer.Interruption, !semanticRefusal {
                        if isCurrent() { progressive?.prepareForReplay() }
                        again()
                        return
                    }
                    // A retagged file makes If-Range return 200 instead of 206. If the length
                    // matches, ask once without If-Range to adopt the new tag; if it changed, fail
                    // as a connection loss so route recovery reopens the song at its place.
                    if abortWhole, let http, Self.isWholeAudioFallback(http), let sentRangeIdentity {
                        if let total = Self.resourceTotalLength(in: http), total != sentRangeIdentity.length {
                            completion(.failed(error: .transport, refreshReason: nil))
                        } else {
                            self.begin(request, progressive: progressive, busy: busy, isRetryAttempt: isRetryAttempt,
                                       skipIfRange: true, isCurrent: isCurrent, onProgress: onProgress, waited: waited,
                                       networkLoss: networkLoss, operation: operation, retire: retire, settle: settle)
                        }
                        return
                    }
                    // A 200 body cut off by a lost connection after some of it arrived is handed to
                    // the validator as received, and URLSession reports it as -1005. No request asks
                    // for an estimated length (spec §12.5): Navidrome's estimate can undershoot a
                    // cold transcode, and the body then stops at an arbitrary earlier write. So the
                    // core validator treats every declared length as exact and refuses the short
                    // body, and the load fails as the lost connection it was. A 200 that declared no
                    // length is never ended this way. If it was chunked, the session's strict
                    // transport has already reported a body whose zero chunk never came as that
                    // -1005, so the load stays the lost connection. Only a close-delimited body has
                    // no framing to check, and a real drop there still passes as the whole
                    // representation.
                    let lostConnectionResponse = error.map { Self.isLostConnection($0) } == true ? http : nil
                    let endedShort = lostConnectionResponse.map {
                        $0.statusCode == 200 && Self.resourceTotalLength(in: $0) != nil
                    } == true && !data.isEmpty
                    // Preserve the account-level refusal, including its Retry-After, for the
                    // validator even when the refused body is cut. It cannot fail over aliases.
                    guard error == nil || endedShort || semanticRefusal else {
                        failTransport(Self.closedFailure(for: error), error)
                        return
                    }
                    guard let http else {
                        completion(.failed(error: .transport, refreshReason: nil))
                        return
                    }
                    // A gateway that could not reach the server is no word of the server's about the song.
                    if unavailableWait == nil, Self.isGatewayWithoutServer(http) {
                        failTransport(.transport, URLError(.cannotConnectToHost))
                        return
                    }
                    if http.statusCode == 429, let busy, !self.lock.withLock({ self.isPrefetch }) {
                        busy.record(http, confirmed: true)
                        return
                    }
                    if skipIfRange, !self.automaticMP3, self.streamsWholeResponses,
                       Self.isWholeAudioFallback(http), request.range.start > 0 {
                        completion(.failed(error: .transport, refreshReason: nil))
                        return
                    }
                    guard http.statusCode != 206 || Self.resourceTotalLength(in: http) != nil else {
                        completion(.failed(
                            error: self.automaticMP3 ? .undecodable : .protocolViolation,
                            refreshReason: .validationFailed
                        ))
                        return
                    }
                    let body = data
                    let response = DulcetPlaybackHTTPResponse(
                        statusCode: http.statusCode,
                        contentType: http.value(forHTTPHeaderField: "Content-Type"),
                        contentLength: Self.resourceTotalLength(in: http),
                        retryAfter: http.value(forHTTPHeaderField: "Retry-After"),
                        acceptRanges: http.value(forHTTPHeaderField: "Accept-Ranges"),
                        contentRange: http.value(forHTTPHeaderField: "Content-Range"),
                        body: body
                    )
                    let validation = self.validator.validate(
                        response: response,
                        expectedContainer: self.expectedContainer,
                        requestedRange: request.range,
                        requiresAudioSignature: request.requiresAudioSignature
                    )
                    if let unavailableWait {
                        if case let .rejected(error, reason) = validation, error == .authentication || error == .forbidden {
                            if let busy { busy.owner?.clearRefusal(generation: busy.generation) }
                            completion(.failed(error: error, refreshReason: reason))
                        } else if let busy, !self.lock.withLock({ self.isPrefetch }) {
                            busy.record(http, confirmed: true)
                        } else {
                            // Match the core's one-day ceiling when passing the wait on to a preload.
                            completion(.failed(error: .serverBusy(retryAfter: min(86_400, unavailableWait)), refreshReason: nil))
                        }
                        return
                    }
                    if http.statusCode != 200, let progressive {
                        self.lock.lock()
                        if self.progressiveBuffer === progressive { self.progressiveBuffer = nil }
                        self.lock.unlock()
                    }
                    switch validation {
                    case let .accepted(contentInformation):
                        if http.statusCode == 206, let took {
                            self.lock.withLock { self.transferObserver }?(.init(bytes: Int64(body.count),
                                wait: took.wait, total: took.total))
                        }
                        if let prefix = operation.prefix, prefix.tag != Self.strongTag(http) {
                            completion(.failed(error: .transport, refreshReason: nil))
                            return
                        }
                        guard self.automaticMP3 else {
                            if self.streamsWholeResponses {
                                let currentIdentity = http.statusCode == 206 && contentInformation.supportsByteRanges &&
                                    contentInformation.contentLength == Self.resourceTotalLength(in: http)
                                    ? Self.strongTag(http).map { RangeIdentity(tag: $0, length: contentInformation.contentLength) }
                                    : nil
                                let lengthMatches = self.lock.withLock { () -> Bool in
                                    if let previous = self.rangeIdentity {
                                        guard contentInformation.contentLength == previous.length else { return false }
                                        self.rangeIdentity = currentIdentity
                                        return true
                                    }
                                    if let currentIdentity { self.rangeIdentity = currentIdentity }
                                    return true
                                }
                                guard lengthMatches else {
                                    completion(.failed(error: .transport, refreshReason: nil))
                                    return
                                }
                            }
                            settle(.loaded(data: body, contentInformation: contentInformation), admitted)
                            return
                        }
                        guard http.statusCode == 206, let tag = Self.strongTag(http),
                              contentInformation.container == .mp3,
                              contentInformation.contentLength == Self.resourceTotalLength(in: http) else {
                            completion(.failed(error: .undecodable, refreshReason: nil))
                            return
                        }
                        let identity = RangeIdentity(tag: tag, length: contentInformation.contentLength)
                        let consistent = self.lock.withLock {
                            if let previous = self.rangeIdentity { return previous == identity }
                            self.rangeIdentity = identity
                            if request.range.start == 0 { self.openingBuffer = progressive }
                            return true
                        }
                        guard consistent else {
                            completion(.failed(error: .undecodable, refreshReason: nil))
                            return
                        }
                        let accepted = DulcetPlaybackContentInformation(contentLength: identity.length,
                            supportsByteRanges: true, container: .mp3)
                        self.delivery?.record(accepted)
                        completion(.loaded(data: body, contentInformation: accepted))
                    case let .rejected(rejection, refreshReason):
                        if endedShort {
                            failTransport(Self.closedFailure(for: error), error)
                        } else {
                            completion(.failed(error: rejection, refreshReason: refreshReason))
                        }
                    }
                }
                operation.install(task: task)
                self.setRedirectCount(0, taskIdentifier: task.taskIdentifier)
                self.lock.lock()
                self.routeBasesByTask[task.taskIdentifier] = authorized.routeBaseURL
                self.routeGenerationsByTask[task.taskIdentifier] = authorized.routeGeneration
                self.transfersByTask[task.taskIdentifier]?.task = task
                self.transfersByTask[task.taskIdentifier]?.capacity = busy
                let cancelled = self.playbackCancelled ||
                    (self.interruptsTransfers && self.transfersByTask[task.taskIdentifier]?.interrupt() != nil)
                self.lock.unlock()
                if cancelled { task.cancel() } else { task.resume() }
            }
        })
    }

    deinit {
        lock.lock()
        let session = initializedSession
        initializedSession = nil
        let transfers = Array(transfersByTask.values)
        let retries = Array(activeRetries.values)
        let held = heldTransfers
        heldTransfers.removeAll()
        transfersByTask.removeAll()
        redirectsByTask.removeAll()
        routeBasesByTask.removeAll()
        routeGenerationsByTask.removeAll()
        lock.unlock()
        // Never construct a session from deinit: its delegate must be a living object. The
        // proxy also lets an already used resource release without a session/delegate cycle.
        session?.invalidateAndCancel()
        held.forEach { $0.operation.cancel() }
        for retry in retries { retry.cancel() }
        for transfer in transfers { transfer.cancellation() }
    }

    /// The statuses the core's `gatewayCannotReachServer` names, unless the server itself said something in the body.
    private static func isGatewayWithoutServer(_ response: HTTPURLResponse) -> Bool {
        guard (502 ... 504).contains(response.statusCode) || (520 ... 524).contains(response.statusCode)
            || response.statusCode == 530 else { return false }
        let type = response.value(forHTTPHeaderField: "Content-Type")?.lowercased() ?? ""
        return !type.contains("json") && !type.contains("xml")
    }

    private static func isWholeAudioFallback(_ response: HTTPURLResponse) -> Bool {
        guard response.statusCode == 200 else { return false }
        let type = response.value(forHTTPHeaderField: "Content-Type")?.lowercased() ?? ""
        return !type.contains("json") && !type.contains("xml") && !type.hasPrefix("text/")
    }

    private static func strongTag(_ response: HTTPURLResponse) -> String? {
        response.value(forHTTPHeaderField: "ETag").flatMap(quotedTag)
    }

    private static func weakTag(_ response: HTTPURLResponse) -> String? {
        guard let tag = response.value(forHTTPHeaderField: "ETag"), tag.hasPrefix("W/") else { return nil }
        return quotedTag(String(tag.dropFirst(2)))
    }

    private static func quotedTag(_ tag: String) -> String? {
        guard tag.utf8.count >= 2,
              tag.first == "\"", tag.last == "\"",
              tag.utf8.dropFirst().dropLast().allSatisfy({ $0 == 33 || (35...126).contains($0) || $0 >= 128 })
        else { return nil }
        return tag
    }

    private static func integerHeader(_ name: String, in response: HTTPURLResponse) -> Int64? {
        response.value(forHTTPHeaderField: name).flatMap(Int64.init)
    }

    private static func resourceTotalLength(in response: HTTPURLResponse) -> Int64? {
        switch response.statusCode {
        case 206:
            guard let contentRange = response.value(forHTTPHeaderField: "Content-Range"),
                  let separator = contentRange.lastIndex(of: "/"),
                  let total = Int64(contentRange[contentRange.index(after: separator)...]),
                  total > 0 else {
                return nil
            }
            return total
        case 200:
            return integerHeader("Content-Length", in: response)
        default:
            return nil
        }
    }

    private static func isLostConnection(_ error: Error) -> Bool {
        let nsError = error as NSError
        return nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorNetworkConnectionLost
    }

    private func setTaskCompletion(
        taskIdentifier: Int, prefetch: Bool,
        abortWholeResponse: Bool = false,
        receive: (@Sendable (Data, URLResponse?) -> Void)? = nil,
        bodySnapshot: (@Sendable () -> Data)? = nil,
        progress: (@Sendable (Bool) -> Void)? = nil,
        cancellation: @escaping @Sendable () -> Void,
        _ completion: @escaping PlaybackTransfer.Completion
    ) {
        let now = monotonicNow()
        lock.lock()
        transfersByTask[taskIdentifier] = PlaybackTransfer(completion: completion, cancellation: cancellation,
            receive: receive, bodySnapshot: bodySnapshot, progress: progress, startedAt: now)
        transfersByTask[taskIdentifier]?.isPrefetch = prefetch
        transfersByTask[taskIdentifier]?.isTimed = !playbackPaused
        transfersByTask[taskIdentifier]?.abortWholeResponse = abortWholeResponse
        lock.unlock()
    }

    fileprivate func receive(_ response: URLResponse, taskIdentifier: Int) -> Bool {
        let now = monotonicNow()
        lock.lock()
        // Keep a refusal's own body for envelope validation, separate from any audio already buffered.
        if let http = response as? HTTPURLResponse, http.statusCode == 429 || http.statusCode == 503 {
            if !isPrefetch { transfersByTask[taskIdentifier]?.capacity?.record(http, confirmed: false) }
            transfersByTask[taskIdentifier]?.receive = nil
            transfersByTask[taskIdentifier]?.bodySnapshot = nil
        }
        transfersByTask[taskIdentifier]?.response = response
        transfersByTask[taskIdentifier]?.answeredAt = now
        let progress = transfersByTask[taskIdentifier]?.progress
        let abort = transfersByTask[taskIdentifier]?.abortWholeResponse == true &&
            (response as? HTTPURLResponse).map(Self.isWholeAudioFallback) == true
        // One that names no length and comes in no chunks ends like one that was cut: nobody could tell that a song is whole.
        let isTooLong = mostInOneAnswer.map { most in
            response.expectedContentLength > most || response.expectedContentLength < 0 &&
                (response as? HTTPURLResponse)?.value(forHTTPHeaderField: "Transfer-Encoding") == nil
        } == true
        if isTooLong { transfersByTask[taskIdentifier]?.isTooLong = true }
        lock.unlock()
        progress?(false)
        return !abort && !isTooLong
    }

    /// False when the answer has grown too long to be read on.
    fileprivate func append(_ data: Data, taskIdentifier: Int) -> Bool {
        lock.lock()
        transfersByTask[taskIdentifier]?.received += Int64(data.count)
        if let mostInOneAnswer, let received = transfersByTask[taskIdentifier]?.received, received > mostInOneAnswer {
            transfersByTask[taskIdentifier]?.isTooLong = true
            lock.unlock()
            return false
        }
        if transfersByTask[taskIdentifier] != nil { receivedBytes &+= UInt64(data.count) }
        let http = transfersByTask[taskIdentifier]?.response as? HTTPURLResponse
        // A song whose turn has come may still have a low-priority task in flight, which measures nothing for it.
        let measuring = throughputSample != nil && !playbackCancelled && transfersByTask[taskIdentifier]?.measuresSpeed == true &&
            transfersByTask[taskIdentifier]?.isPrefetch == isPrefetch &&
            (http?.statusCode == 200 || http?.statusCode == 206)
        let sample = measuring ? transfersByTask[taskIdentifier]?.measure(data.count) : nil
        if measuring && openingWindowPending {
            if sample != nil || data.count >= 32 * 1024 {
                openingWindowPending = false
            } else if transfersByTask[taskIdentifier]?.body.isEmpty == true, !streamsWholeResponses,
                      let http, let total = Self.resourceTotalLength(in: http), total > 32 * 1024 {
                let started = PlaybackTransfer.Timestamp()
                DispatchQueue.global().asyncAfter(deadline: .now() + 2) { [weak self] in
                    guard let self, started.elapsed(to: .init()) != nil else { return }
                    let expired = self.lock.withLock {
                        guard self.openingWindowPending, !self.playbackCancelled,
                              self.transfersByTask[taskIdentifier]?.measuresSpeed == true else { return false }
                        self.openingWindowPending = false
                        return true
                    }
                    // Less than 32 KiB in two seconds, even if callbacks stopped.
                    if expired { self.throughputSample?(32 * 1024 * 0.008 / 2, total) }
                }
            }
        }
        transfersByTask[taskIdentifier]?.retain(data)
        let receive = transfersByTask[taskIdentifier]?.receive
        let response = transfersByTask[taskIdentifier]?.response
        let progress = transfersByTask[taskIdentifier]?.progress
        lock.unlock()
        if let sample, let http = response as? HTTPURLResponse, [200, 206].contains(http.statusCode) {
            throughputSample?(sample, Self.resourceTotalLength(in: http) ?? 0)
        }
        if !data.isEmpty, http?.statusCode == 200 || http?.statusCode == 206 { progress?(true) }
        receive?(data, response)
        return true
    }

    fileprivate func completeTransfer(_ task: URLSessionTask, error: Error?) {
        let now = monotonicNow()
        lock.lock()
        let transfer = transfersByTask.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        guard let transfer else { return }
        if transfer.isTooLong {
            transfer.completion(Data(), transfer.response, URLError(.dataLengthExceedsMaximum), nil)
        } else if transfer.interrupted, (error as? URLError)?.code == .cancelled {
            transfer.completion(transfer.body, transfer.response, PlaybackTransfer.Interruption(), nil)
        } else {
            transfer.completion(transfer.completedBody, transfer.response ?? task.response, error, transfer.took(until: now))
        }
    }

    private static func closedFailure(for error: Error?) -> DulcetPlaybackFailure {
        DulcetApplePlaybackErrorSanitizer.urlSessionFailure(error)
    }

    private func redirectCount(taskIdentifier: Int) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return redirectsByTask[taskIdentifier, default: 0]
    }

    private func setRedirectCount(_ count: Int, taskIdentifier: Int) {
        lock.lock()
        redirectsByTask[taskIdentifier] = count
        lock.unlock()
    }

    private func clearRedirectCount(taskIdentifier: Int?) {
        guard let taskIdentifier else { return }
        lock.lock()
        redirectsByTask.removeValue(forKey: taskIdentifier)
        routeBasesByTask.removeValue(forKey: taskIdentifier)
        routeGenerationsByTask.removeValue(forKey: taskIdentifier)
        lock.unlock()
    }
}

struct PlaybackTransfer {
    fileprivate var capacity: PlaybackCapacity?
    weak var task: URLSessionTask?
    struct Interruption: Error {}
    private(set) var interrupted = false

    mutating func interrupt() -> URLSessionTask? {
        guard !interrupted, let task else { return nil }
        interrupted = true
        return task
    }

    private(set) var body = Data()
    var response: URLResponse?
    typealias Took = (wait: TimeInterval, total: TimeInterval)
    typealias Completion = @Sendable (Data, URLResponse?, Error?, Took?) -> Void
    let completion: Completion
    let cancellation: @Sendable () -> Void
    var receive: (@Sendable (Data, URLResponse?) -> Void)?
    var bodySnapshot: (@Sendable () -> Data)?
    let progress: (@Sendable (Bool) -> Void)?
    private let startedAt: ContinuousClock.Instant
    var answeredAt: ContinuousClock.Instant?
    /// False once a pause or another network fell into it, and when it began during a pause: the app can
    /// be asleep then.
    var isTimed = true
    /// Cancel a whole 200 answer on its headers so a ranged retry can adopt a new tag without reading the full file.
    var abortWholeResponse = false
    var received: Int64 = 0
    var isTooLong = false

    /// How long the whole range took, however small or quick it was.
    func took(until end: ContinuousClock.Instant) -> Took? {
        guard isTimed, let answeredAt else { return nil }
        return (startedAt.duration(to: answeredAt).playbackSeconds, startedAt.duration(to: end).playbackSeconds)
    }

    init(completion: @escaping Completion,
        cancellation: @escaping @Sendable () -> Void,
        receive: (@Sendable (Data, URLResponse?) -> Void)?,
        bodySnapshot: (@Sendable () -> Data)? = nil,
        progress: (@Sendable (Bool) -> Void)? = nil,
        startedAt: ContinuousClock.Instant = .now) {
        self.startedAt = startedAt
        self.completion = completion; self.cancellation = cancellation
        self.receive = receive; self.bodySnapshot = bodySnapshot; self.progress = progress
    }

    // Measure payload only. A single coalesced callback has no observable transfer
    // interval. Ignore it instead of classifying a burst as an infinitely fast link.
    struct Timestamp {
        let uptime: TimeInterval
        let wall: TimeInterval

        init(uptime: TimeInterval = ProcessInfo.processInfo.systemUptime, wall: TimeInterval = Date.timeIntervalSinceReferenceDate) {
            self.uptime = uptime
            self.wall = wall
        }

        func elapsed(to end: Timestamp) -> TimeInterval? {
            let delta = end.uptime - uptime
            // Uptime stops during sleep. Also discard wall-clock adjustments.
            return delta >= 0 && abs(end.wall - wall - delta) < 0.25 ? delta : nil
        }
    }

    private var sampleStart: Timestamp?
    private var sampleBytes = 0
    private var windowTarget = 32 * 1024

    var measuresSpeed = true
    var isPrefetch = false

    mutating func measure(_ bytes: Int, now: Timestamp = .init()) -> Double? {
        guard measuresSpeed else { return nil }
        if let start = sampleStart, start.elapsed(to: now) == nil {
            sampleStart = nil
            sampleBytes = 0
            windowTarget = 32 * 1024
        }
        sampleBytes += bytes
        guard let start = sampleStart else {
            if sampleBytes >= 1024 {
                sampleStart = now
                windowTarget = max(16 * 1024, windowTarget - sampleBytes)
                sampleBytes = 0
            }
            return nil
        }
        guard sampleBytes >= windowTarget, let elapsed = start.elapsed(to: now), elapsed > 0 else { return nil }
        let kbps = Double(sampleBytes) * 0.008 / elapsed
        sampleStart = now
        sampleBytes = 0
        windowTarget = 32 * 1024
        return kbps
    }

    mutating func retain(_ data: Data) {
        // A progressive receiver owns the complete representation already. Retaining another
        // growing Data here would allocate a second full body while the stream is in flight.
        if receive == nil { body.append(data) }
    }

    var completedBody: Data { bodySnapshot?() ?? body }
}

/// Low Data Mode is on for the network in use.
public enum DulcetLowDataMode {
    private static let state = OSAllocatedUnfairLock(initialState: false)
    public static var isOn: Bool {
        get { state.withLock { $0 } }
        set { state.withLock { $0 = newValue } }
    }
}

/// Told of every piece of a song that arrives. While they do, a line that brings nothing else is slow, not dead.
public enum DulcetServerSigns {
    /// Set once, before anything plays.
    nonisolated(unsafe) public static var heard: (@Sendable () -> Void)?
}

/// URLSession retains its delegate until invalidation completes. The delegate must not retain
/// the resource which owns that session, including while a cancelled task is being torn down.
private final class PlaybackSessionDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private weak var owner: DulcetURLSessionPlaybackResource?

    init(owner: DulcetURLSessionPlaybackResource) { self.owner = owner }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
        completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        guard let owner else { completionHandler(.cancel); return }
        let allow = owner.receive(response, taskIdentifier: dataTask.taskIdentifier)
        completionHandler(allow ? .allow : .cancel)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        DulcetServerSigns.heard?()
        owner?.urlSession(session, dataTask: dataTask, didReceive: data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        owner?.urlSession(session, task: task, didCompleteWithError: error)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let owner else { completionHandler(nil); return }
        owner.urlSession(session, task: task, willPerformHTTPRedirection: response,
                         newRequest: request, completionHandler: completionHandler)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        guard let owner else { completionHandler(.cancelAuthenticationChallenge, nil); return }
        owner.urlSession(session, task: task, didReceive: challenge, completionHandler: completionHandler)
    }
}

extension DulcetURLSessionPlaybackResource: URLSessionDataDelegate {
    public func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if !append(data, taskIdentifier: dataTask.taskIdentifier) { dataTask.cancel() }
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        completeTransfer(task, error: error)
    }

    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let sourceURL = response.url, let proposedURL = request.url else {
            task.cancel()
            completionHandler(nil)
            return
        }
        let redirects = redirectCount(taskIdentifier: task.taskIdentifier)
        lock.lock()
        let capturedBase = routeBasesByTask[task.taskIdentifier]
        let capturedGeneration = routeGenerationsByTask[task.taskIdentifier]
        lock.unlock()
        let decision: DulcetPlaybackRedirectDecision
        if let capturedBase, let capturedGeneration, let scoped = redirectEvaluator as? any DulcetPlaybackScopedRedirectEvaluating {
            decision = scoped.evaluate(routeBaseURL: capturedBase, routeGeneration: capturedGeneration, sourceURL: sourceURL,
                proposedURL: proposedURL, redirectsAlreadyFollowed: redirects)
        } else {
            decision = redirectEvaluator.evaluate(sourceURL: sourceURL,
                proposedURL: proposedURL, redirectsAlreadyFollowed: redirects)
        }
        switch decision {
        case .followPreservingRequest:
            setRedirectCount(redirects + 1, taskIdentifier: task.taskIdentifier)
            completionHandler(request.keepingAuthorization(of: task.originalRequest))
        case let .followStrippingQueryItems(names):
            guard let sanitized = request.removingQueryItems(named: names) else {
                task.cancel()
                completionHandler(nil)
                return
            }
            setRedirectCount(redirects + 1, taskIdentifier: task.taskIdentifier)
            completionHandler(sanitized.keepingAuthorization(of: task.originalRequest))
        case .reject:
            // nil alone asks URLSession for the redirect body. A refused media URL is
            // terminal; the source strict protocol has already handed off and retired.
            task.cancel()
            completionHandler(nil)
        }
    }

    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        if challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust {
            completionHandler(.performDefaultHandling, nil)
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }
}

public extension URLRequest {
    /// For the request a redirect leads to. URLSession takes `Authorization` off all of them. On the same server a device's own key
    /// belongs there, or it refuses; at any other it must never arrive, whoever built the request and whatever redirects came before.
    func keepingAuthorization(of original: URLRequest?) -> URLRequest {
        var copy = self
        copy.setValue(nil, forHTTPHeaderField: "Authorization")
        guard let key = original?.value(forHTTPHeaderField: "Authorization"), let from = original?.url, let to = url,
              let host = from.host?.lowercased(), host == to.host?.lowercased(),
              from.portUnlessUsual == to.portUnlessUsual,
              from.scheme?.lowercased() == to.scheme?.lowercased() || to.scheme?.lowercased() == "https" else { return copy }
        copy.setValue(key, forHTTPHeaderField: "Authorization")
        return copy
    }
}

private extension URL {
    var portUnlessUsual: Int? { port == (scheme?.lowercased() == "https" ? 443 : 80) ? nil : port }
}

private extension URLRequest {
    func removingQueryItems(named names: Set<String>) -> URLRequest? {
        guard let url, var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        components.queryItems = components.queryItems?.filter { !names.contains($0.name) }
        guard let sanitizedURL = components.url else { return nil }
        var copy = self
        copy.url = sanitizedURL
        return copy
    }
}

private typealias PlaybackPrefix = (data: Data, totalLength: Int64, tag: String?, weakTag: String?, lastModified: String?)

private final class CompositePlaybackLoadOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    private let lock = NSLock()
    private var received: PlaybackPrefix?
    var prefix: PlaybackPrefix? {
        get { lock.withLock { received } }
        set { lock.withLock { received = newValue } }
    }
    private var authorization: (any DulcetPlaybackResourceLoadOperation)?
    private var task: URLSessionTask?
    private var cancelled = false
    private var whileWaiting: (@Sendable () -> Void)?

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    /// Its transfer doesn't begin yet. False when it is cancelled already; cancelled from now on, it ends at
    /// once with `cancellation`.
    func waits(_ cancellation: @escaping @Sendable () -> Void) -> Bool {
        lock.withLock {
            guard !cancelled else { return false }
            whileWaiting = cancellation
            return true
        }
    }

    /// True for the one who lets it go on. A cancellation that came first has ended it.
    func resumes() -> Bool {
        lock.withLock {
            defer { whileWaiting = nil }
            return whileWaiting != nil
        }
    }

    var taskIdentifier: Int? {
        lock.lock()
        defer { lock.unlock() }
        return task?.taskIdentifier
    }

    func install(authorization: any DulcetPlaybackResourceLoadOperation) {
        lock.lock()
        self.authorization = authorization
        let shouldCancel = cancelled
        lock.unlock()
        if shouldCancel { authorization.cancel() }
    }

    func install(task: URLSessionTask) {
        lock.lock()
        self.task = task
        let shouldCancel = cancelled
        lock.unlock()
        if shouldCancel { task.cancel() }
    }

    func cancel() {
        lock.lock()
        cancelled = true
        let authorization = authorization
        let task = task
        let waiting = whileWaiting
        whileWaiting = nil
        lock.unlock()
        authorization?.cancel()
        task?.cancel()
        waiting?()
    }
}

private struct PlaybackCapacity: Sendable {
    weak var owner: RetryingPlaybackLoadOperation?
    let generation: UInt64

    func deferIfBusy(_ start: @escaping @Sendable () -> Void) -> Bool {
        owner?.deferIfBusy(generation: generation, start) ?? true
    }

    func record(_ response: HTTPURLResponse, confirmed: Bool) {
        let delay = TimeInterval.parsedRetryAfter(response.value(forHTTPHeaderField: "Retry-After"), now: Date())
        guard response.statusCode == 429 || delay != nil else { return }
        owner?.waitForCapacity(after: delay, generation: generation, confirmed: confirmed)
    }
}

/// One logical read that may be asked of the network more than once
/// (``DulcetPlaybackTransportRetryPolicy``). Its completion runs exactly once: with the read's
/// own outcome, or `.cancelled` when cancelled while waiting to ask again.
private final class RetryingPlaybackLoadOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    private let lock = NSLock()
    private var completion: PlaybackLoadCompletion?
    private let budget: TimeInterval
    private let onStall: @Sendable (RetryingPlaybackLoadOperation) -> Void
    private var onFinish: (@Sendable () -> Void)?
    private var inner: (any DulcetPlaybackResourceLoadOperation)?
    private var pending: DispatchWorkItem?
    private var retryWork: (@Sendable () -> Void)?
    private var restartWork: (@Sendable () -> Void)?
    private var cancelled = false
    private var losses = 0
    private var busyWithoutRetryAfter = 0
    private var attemptGeneration: UInt64 = 0
    private var lastGeneration: UInt64 = 0
    private var receivedProgress = false
    /// When the current attempt last brought something, or began.
    private var lastSign: TimeInterval = 0
    /// The attempt beside the current one. It takes its place with the first thing it brings.
    private var beside: (generation: UInt64, operation: (any DulcetPlaybackResourceLoadOperation)?)?
    /// Monotonic: the budget is a duration, never a wall-clock difference.
    private var firstLoss: TimeInterval?
    private var pausedAt: TimeInterval?
    private var paused: Bool { pausedAt != nil }
    private var watcher: DispatchSourceTimer?
    private var busyDeadline: DispatchTime?
    // Headers block both reads immediately. A sign-in envelope can withdraw its own wait.
    private var refusals: [UInt64: TimeInterval] = [:]

    var waitingForServerCapacity: Bool {
        lock.withLock { capacityDeadline != nil || busyDeadline.map { $0 > .now() } == true }
    }

    private var capacityDeadline: DispatchTime? {
        guard let until = refusals.values.max() else { return nil }
        let remaining = until - ProcessInfo.processInfo.systemUptime
        return remaining > 0 ? .now() + remaining : nil
    }

    func deferIfBusy(generation: UInt64, _ start: @escaping @Sendable () -> Void) -> Bool {
        lock.withLock {
            guard !cancelled, completion != nil, generation == attemptGeneration || generation == beside?.generation else { return true }
            // A parallel refusal can arrive after the retry was scheduled, even during authorization.
            let deadline = capacityDeadline
            guard waitFitsLocked(deadline, generation: generation) else { return true }
            guard let deadline else { return false }
            DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: deadline, execute: start)
            return true
        }
    }

    func clearRefusal(generation: UInt64) {
        lock.withLock { refusals[generation] = nil }
    }

    init(
        budget: TimeInterval,
        onStall: @escaping @Sendable (RetryingPlaybackLoadOperation) -> Void,
        onFinish: @escaping @Sendable () -> Void,
        completion: @escaping PlaybackLoadCompletion
    ) {
        self.budget = budget
        self.onStall = onStall
        self.onFinish = onFinish
        self.completion = completion
    }

    func beginAttempt(restart: @escaping @Sendable () -> Void) -> (generation: UInt64, isRetry: Bool)? {
        lock.lock()
        defer { lock.unlock() }
        guard !cancelled, completion != nil else { return nil }
        if paused, restartWork != nil {
            retryWork = restart
            return nil
        }
        attemptGeneration = nextGeneration()
        receivedProgress = false
        lastSign = ProcessInfo.processInfo.systemUptime
        restartWork = restart
        return (attemptGeneration, losses > 0)
    }

    private func nextGeneration() -> UInt64 {
        lastGeneration &+= 1
        return lastGeneration
    }

    /// When to look again, and the number of an attempt to be made beside the current one if that has brought nothing
    /// for `silence`. Nil once the read is over.
    func look(for silence: TimeInterval, asks: Bool) -> (wait: TimeInterval, beside: UInt64?)? {
        lock.lock()
        guard !cancelled, completion != nil else { lock.unlock(); return nil }
        let left = lastSign + silence - ProcessInfo.processInfo.systemUptime
        guard asks, !paused, inner != nil, busyDeadline == nil, capacityDeadline == nil, left <= 0 else {
            lock.unlock()
            return (left > 0 ? left : silence, nil)
        }
        let former = beside?.operation
        let generation = nextGeneration()
        beside = (generation, nil)
        lock.unlock()
        former?.cancel()
        return (silence, generation)
    }

    func isCurrent(generation: UInt64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return !cancelled && attemptGeneration == generation
    }

    /// Time a transfer was kept waiting on purpose is no part of an outage.
    func excuse(_ seconds: TimeInterval) {
        lock.withLock {
            firstLoss? += seconds
            lastSign = ProcessInfo.processInfo.systemUptime
        }
    }

    private var savedPrefix: PlaybackPrefix?
    var currentPrefix: PlaybackPrefix? {
        lock.withLock { (inner as? CompositePlaybackLoadOperation)?.prefix ?? savedPrefix }
    }

    var currentTaskIdentifier: Int? {
        lock.withLock { (inner as? CompositePlaybackLoadOperation)?.taskIdentifier }
    }

    func noteProgress(generation: UInt64, receivedBytes: Bool) {
        lock.lock()
        let overtakes = generation == beside?.generation
        guard !cancelled, completion != nil, overtakes || generation == attemptGeneration else { lock.unlock(); return }
        if overtakes {
            guard receivedBytes else { lock.unlock(); return }
        } else if !receivedBytes {
            lastSign = ProcessInfo.processInfo.systemUptime
            lock.unlock()
            return
        }
        let slower = overtakes ? inner : beside?.operation
        var waiting: DispatchWorkItem?
        if overtakes {
            inner = beside?.operation
            savedPrefix = nil
            attemptGeneration = generation
            waiting = pending
            pending = nil
            retryWork = nil
            busyDeadline = nil
        }
        beside = nil
        busyWithoutRetryAfter = 0
        receivedProgress = true
        lastSign = ProcessInfo.processInfo.systemUptime
        lock.unlock()
        waiting?.cancel()
        slower?.cancel()
    }

    func install(_ operation: any DulcetPlaybackResourceLoadOperation, generation: UInt64) {
        lock.lock()
        let isWanted = !cancelled && completion != nil
        if isWanted, attemptGeneration == generation {
            inner = operation
        } else if isWanted, beside?.generation == generation {
            beside?.operation = operation
        } else {
            lock.unlock()
            operation.cancel()
            return
        }
        lock.unlock()
    }

    enum RetryDecision {
        case retry(TimeInterval)
        case budgetExhausted
        case superseded
    }

    /// Counts one more loss and answers whether to retry after a delay, give up because the
    /// policy's budget is spent, or ignore a cancelled/superseded attempt.
    func nextDelay(_ policy: DulcetPlaybackTransportRetryPolicy, generation: UInt64, prefix: PlaybackPrefix?) -> RetryDecision {
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        defer { lock.unlock() }
        guard !cancelled, completion != nil, attemptGeneration == generation else { return .superseded }
        savedPrefix = prefix
        losses += 1
        let first = firstLoss ?? now
        firstLoss = first
        if let delay = policy.delay(afterFailures: losses, elapsed: max(0, (pausedAt ?? now) - first)) {
            return .retry(delay)
        }
        return .budgetExhausted
    }

    func watch(after delay: TimeInterval, check: @escaping @Sendable () -> TimeInterval?) {
        lock.withLock {
            guard completion != nil else { return }
            let timer = DispatchSource.makeTimerSource(queue: .global(qos: .userInitiated))
            watcher = timer
            timer.setEventHandler { [weak self] in
                guard let self, let wait = check() else { return }
                self.lock.withLock {
                    if !self.paused { self.watcher?.schedule(deadline: .now() + wait) }
                }
            }
            if !paused { timer.schedule(deadline: .now() + delay) }
            timer.activate()
        }
    }

    func setPlaybackPaused(_ value: Bool) {
        lock.withLock {
            guard value != paused, completion != nil else { return }
            let now = ProcessInfo.processInfo.systemUptime
            if value {
                pausedAt = now
                pending?.cancel()
                pending = nil
                watcher?.schedule(deadline: .distantFuture)
            } else {
                // Pause spends none of the loss budget. The server's deadline still runs.
                if let firstLoss, let pausedAt { self.firstLoss = firstLoss + now - max(pausedAt, firstLoss) }
                pausedAt = nil
                if let work = retryWork ?? (busyDeadline == nil ? nil : restartWork) {
                    scheduleLocked(deadline: max(busyDeadline ?? .now(), capacityDeadline ?? .now()),
                                   generation: attemptGeneration, work)
                }
                watcher?.schedule(deadline: .now())
            }
        }
    }

    func waitForCapacity(after requested: TimeInterval?, generation: UInt64, confirmed: Bool) {
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        guard !cancelled, completion != nil, attemptGeneration == generation || beside?.generation == generation,
              let restartWork else { lock.unlock(); return }
        if refusals[generation] == nil {
            let delay: TimeInterval
            if let requested {
                busyWithoutRetryAfter = 0
                delay = requested
            } else {
                let delays: [TimeInterval] = [1, 2, 4, 8, 15]
                delay = delays[min(busyWithoutRetryAfter, delays.count - 1)]
                busyWithoutRetryAfter += 1
            }
            refusals = refusals.filter { $0.value > now || $0.key == attemptGeneration || $0.key == beside?.generation }
            refusals[generation] = now + delay
            firstLoss = firstLoss ?? now
        }
        // The original can still deliver. Only its own refusal needs a scheduled restart.
        guard confirmed, attemptGeneration == generation, let until = refusals.values.max() else {
            lock.unlock()
            return
        }
        let remaining = max(0, until - now)
        savedPrefix = (inner as? CompositePlaybackLoadOperation)?.prefix ?? savedPrefix
        inner = nil
        let deadline = DispatchTime.now() + remaining
        busyDeadline = deadline
        if !paused { scheduleLocked(deadline: deadline, generation: generation, restartWork) }
        lock.unlock()
    }

    func schedule(
        after delay: TimeInterval,
        generation: UInt64,
        _ work: @escaping @Sendable () -> Void
    ) -> Bool {
        lock.withLock {
            guard !cancelled, completion != nil, attemptGeneration == generation else { return false }
            if let deadline = capacityDeadline {
                busyDeadline = max(deadline, .now() + delay)
                inner = nil
                if !paused, let busyDeadline { scheduleLocked(deadline: busyDeadline, generation: generation, work) }
            } else {
                retryWork = work
                inner = nil
                if !paused { scheduleLocked(deadline: .now() + delay, generation: generation, work) }
            }
            return true
        }
    }

    private func waitFitsLocked(_ deadline: DispatchTime?, generation: UInt64) -> Bool {
        guard let firstLoss, let until = refusals.values.max() else { return true }
        let now = ProcessInfo.processInfo.systemUptime
        let elapsed = max(0, (pausedAt ?? now) - firstLoss)
        let remaining = max(0, until - now)
        let wait = deadline.map { max(0, Double($0.uptimeNanoseconds) - Double(DispatchTime.now().uptimeNanoseconds)) / 1e9 } ?? 0
        guard elapsed + max(remaining, wait) > budget else { return true }
        // Play can be holding the resource lock that completion takes.
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.completeAttempt(.failed(error: .serverBusy(retryAfter: remaining.rounded(.up)), refreshReason: nil),
                                  generation: generation)
        }
        return false
    }

    private func scheduleLocked(deadline: DispatchTime, generation: UInt64, _ work: @escaping @Sendable () -> Void) {
        guard waitFitsLocked(deadline, generation: generation) else { return }
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.lock.lock()
            let proceeds = !self.cancelled && !self.paused && self.pending != nil && self.attemptGeneration == generation
            if proceeds {
                self.pending = nil
                self.busyDeadline = nil
                self.retryWork = nil
            }
            self.lock.unlock()
            if proceeds { work() }
        }
        pending = item
        inner = nil
        DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: deadline, execute: item)
    }

    func wake(cancelInFlight: Bool) {
        lock.lock()
        guard !cancelled, completion != nil else { lock.unlock(); return }
        guard !paused, capacityDeadline == nil else { lock.unlock(); return }
        if let pending, let work = retryWork {
            self.pending = nil
            self.retryWork = nil
            self.attemptGeneration = nextGeneration()
            lock.unlock()
            pending.cancel()
            DispatchQueue.global(qos: .userInitiated).async(execute: work)
            return
        }
        if cancelInFlight, busyDeadline == nil, let oldInner = inner, let work = restartWork {
            if receivedProgress {
                lock.unlock()
                DispatchQueue.global(qos: .userInitiated).async { self.onStall(self) }
                return
            }
            self.inner = nil
            self.attemptGeneration = nextGeneration()
            let beside = self.beside?.operation
            self.beside = nil
            lock.unlock()
            beside?.cancel()
            oldInner.cancel()
            DispatchQueue.global(qos: .userInitiated).async(execute: work)
            return
        }
        lock.unlock()
    }

    func completeAttempt(_ outcome: DulcetPlaybackResourceLoadOutcome, admitted: PlaybackAuthority? = nil, generation: UInt64) {
        finish(outcome, admitted: admitted, of: generation)
    }

    func finish(_ outcome: DulcetPlaybackResourceLoadOutcome, admitted: PlaybackAuthority? = nil, of generation: UInt64? = nil) {
        lock.lock()
        if let generation, generation != attemptGeneration { lock.unlock(); return }
        let completion = completion
        let onFinish = onFinish
        self.completion = nil
        self.onFinish = nil
        watcher?.cancel()
        watcher = nil
        self.retryWork = nil
        self.restartWork = nil
        self.inner = nil
        let beside = self.beside?.operation
        self.beside = nil
        let pending = self.pending
        self.pending = nil
        lock.unlock()
        beside?.cancel()
        pending?.cancel()
        onFinish?()
        completion?(outcome, admitted)
    }

    func cancel() {
        lock.lock()
        cancelled = true
        attemptGeneration = nextGeneration()
        let inner = inner
        self.inner = nil
        let pending = pending
        self.pending = nil
        self.retryWork = nil
        self.restartWork = nil
        lock.unlock()
        pending?.cancel()
        inner?.cancel()
        finish(.cancelled)
    }
}

/// Whether the route a response was authorized for is still admitted.
private typealias PlaybackAuthority = @Sendable () -> Bool
/// How a read ended, and with bytes the authority of the one attempt they came from.
private typealias PlaybackLoadCompletion = @Sendable (DulcetPlaybackResourceLoadOutcome, PlaybackAuthority?) -> Void

/// One range that is read once for everyone who asks for it: the opening range of an original file, or a piece read
/// ahead. AVFoundation asks for two bytes and then again
/// from zero; both get the one validated answer, which stays with its song. An answer longer than
/// the range (a server that ignores it sends the whole file) is for those waiting and not kept.
private final class SharedOpeningRead: @unchecked Sendable {
    typealias Completion = @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    let range: DulcetPlaybackByteRange
    /// How the resource already ended, or nil if it may deliver.
    private let claimDelivery: @Sendable () -> DulcetPlaybackResourceLoadOutcome?
    private let lock = NSLock()
    private var waiting: [(id: UUID, completion: Completion)] = []
    private var operation: (any DulcetPlaybackResourceLoadOperation)?
    private var ended = false
    private var kept: (answer: DulcetPlaybackResourceLoadOutcome, admitted: PlaybackAuthority?)?

    init(range: DulcetPlaybackByteRange, claimDelivery: @escaping @Sendable () -> DulcetPlaybackResourceLoadOutcome?) {
        self.range = range
        self.claimDelivery = claimDelivery
    }

    /// Nil when this read already ended and has no bytes to hand out.
    func subscribe(_ completion: @escaping Completion) -> (any DulcetPlaybackResourceLoadOperation)? {
        let id = UUID()
        let (ended, kept, operation) = lock.withLock {
            if !self.ended { waiting.append((id, completion)) }
            return (self.ended, self.kept, self.operation)
        }
        guard ended else { return ProgressivePlaybackSubscription { [weak self] in self?.cancel(id) } }
        guard let kept, kept.admitted?() ?? true else {
            // A read that was given up is stopped for sure before the next one starts.
            operation?.cancel()
            return nil
        }
        completion(claimDelivery() ?? kept.answer)
        return ProgressivePlaybackSubscription {}
    }

    func install(_ operation: any DulcetPlaybackResourceLoadOperation) {
        let running = lock.withLock {
            if !ended { self.operation = operation }
            return !ended
        }
        if !running { operation.cancel() }
    }

    func finish(_ answer: DulcetPlaybackResourceLoadOutcome, admitted: PlaybackAuthority?) {
        let first = lock.withLock {
            defer { ended = true; operation = nil }
            if !ended, case let .loaded(data, _) = answer, Int64(data.count) <= range.length { kept = (answer, admitted) }
            return !ended
        }
        guard first else { return }
        // One at a time: whoever gets the bytes first may give up the other or the whole song, or see
        // the route go.
        while let id = lock.withLock({ waiting.first?.id }) {
            var outcome = answer
            if case .loaded = answer, admitted?() == false { outcome = .failed(error: .transport, refreshReason: nil) }
            guard let completion = take(id) else { continue }
            if case .loaded = outcome, let ended = claimDelivery() { outcome = ended }
            completion(outcome)
        }
    }

    /// Whoever takes a waiting question out is the only one to answer it.
    private func take(_ id: UUID) -> Completion? {
        lock.withLock { waiting.firstIndex { $0.id == id }.map { waiting.remove(at: $0).completion } }
    }

    /// The transfer stops with the last one waiting for it.
    private func cancel(_ id: UUID) {
        guard let completion = take(id) else { return }
        let running = lock.withLock { () -> (any DulcetPlaybackResourceLoadOperation)? in
            guard waiting.isEmpty, !ended else { return nil }
            ended = true
            return operation
        }
        running?.cancel()
        completion(.cancelled)
    }
}

/// One cold stream belongs to one prepared attempt. AVFoundation's small header reads and later
/// reads subscribe to the same received representation instead of opening the song again.
private final class ProgressivePlaybackBuffer: @unchecked Sendable {
    private struct Subscriber {
        let request: DulcetPlaybackResourceLoadRequest
        var offset: Int64
        let receive: @Sendable (Data, DulcetPlaybackContentInformation) -> Void
        let completion: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    }
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.playback-progressive")
    private var start: Int64
    private let validatePrefix: @Sendable (DulcetPlaybackHTTPResponse) -> DulcetPlaybackResponseValidation
    private var authority: @Sendable () -> Bool = { true }
    private var primary: (any DulcetPlaybackResourceLoadOperation)?
    private var subscribers: [UUID: Subscriber] = [:]
    private var body = Data()
    private var read: UUID?
    private var replayOffset: Int?
    private var information: DulcetPlaybackContentInformation?
    private var terminal: DulcetPlaybackResourceLoadOutcome?
    private var retired = false
    private var wholeRepresentationObserver: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    private var notifiedWholeRepresentation = false

    init(
        start: Int64,
        validatePrefix: @escaping @Sendable (DulcetPlaybackHTTPResponse) -> DulcetPlaybackResponseValidation,
        wholeRepresentationObserver: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)? = nil
    ) {
        self.start = start
        self.validatePrefix = validatePrefix
        self.wholeRepresentationObserver = wholeRepresentationObserver
    }
    func setWholeRepresentationObserver(_ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?) {
        queue.async {
            self.wholeRepresentationObserver = observer
            if let observer, !self.notifiedWholeRepresentation, !self.retired, self.authority(),
               self.start == 0, case let .loaded(data, information) = self.terminal,
               !data.isEmpty, Int64(data.count) == information.contentLength {
                self.notifiedWholeRepresentation = true
                observer(data, information)
            }
        }
    }
    func retire() { queue.async { self.retired = true } }
    func setAuthority(_ authority: @escaping @Sendable () -> Bool) { queue.async { self.authority = authority } }
    func install(_ primary: any DulcetPlaybackResourceLoadOperation) {
        queue.async { self.primary = primary; if self.terminal != nil { primary.cancel() } }
    }
    func subscribe(_ request: DulcetPlaybackResourceLoadRequest,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        let id = UUID()
        queue.async {
            self.subscribers[id] = Subscriber(request: request, offset: request.range.start,
                receive: receive, completion: completion)
            self.drain()
        }
        return ProgressivePlaybackSubscription { [weak self] in
            self?.queue.async { [weak self] in
                guard let self, let subscriber = self.subscribers.removeValue(forKey: id) else { return }
                subscriber.completion(.cancelled)
                // AVFoundation cancels speculative reads before asking for another window
                // (including tail metadata). The resource, not a read subscription, owns the
                // captured transfer; retiring the asset releases it and cancels its session.

            }
        }
    }
    // A whole transcode cannot resume by range. Check the bytes already handed out
    // against its new beginning before appending anything else.
    func prepareForReplay() {
        queue.async {
            if self.information != nil { self.replayOffset = 0 }
        }
    }

    /// The bytes of one `read`. Another one that takes its place starts from the beginning again.
    func append(_ data: Data, response: URLResponse?, of read: UUID) {
        queue.async {
            guard self.terminal == nil, !self.retired else { return }
            var data = data
            if let offset = self.replayOffset {
                let end = min(offset + data.count, self.body.count)
                guard let http = response as? HTTPURLResponse, http.statusCode == 200,
                      http.value(forHTTPHeaderField: "Content-Length").flatMap(Int64.init) == self.information?.contentLength,
                      self.body[offset..<end].elementsEqual(data.prefix(end - offset)) else {
                    self.reject(.transport)
                    return
                }
                self.read = read
                self.replayOffset = end < self.body.count ? end : nil
                data = Data(data.dropFirst(end - offset))
                if data.isEmpty { return }
            }
            if read != self.read {
                guard self.information == nil else { return }
                self.body = Data()
                self.read = read
            }
            guard self.authority() else { self.reject(.transport); return }
            if self.body.isEmpty, let http = response as? HTTPURLResponse, http.statusCode == 200 {
                self.start = 0 // A server that ignored Range answered the representation from zero.
            }
            self.body.append(data)
            // A real, exact-framed200 can publish before EOF. Unknown lengths and ranges retain
            // the existing complete-body validator; they cannot borrow a fabricated total.
            if self.information == nil, let http = response as? HTTPURLResponse,
               http.statusCode == 200, self.start == 0,
               let length = http.value(forHTTPHeaderField: "Content-Length").flatMap(Int64.init), length > 0,
               self.body.count >= min(4096, length) {
                guard self.body.count <= length else { self.reject(.protocolViolation); return }
                let prefix = DulcetPlaybackHTTPResponse(statusCode: http.statusCode,
                    contentType: http.value(forHTTPHeaderField: "Content-Type"), contentLength: length,
                    retryAfter: http.value(forHTTPHeaderField: "Retry-After"),
                    acceptRanges: http.value(forHTTPHeaderField: "Accept-Ranges"),
                    contentRange: http.value(forHTTPHeaderField: "Content-Range"), body: Data(self.body.prefix(4096)))
                switch self.validatePrefix(prefix) {
                case let .accepted(information):
                    guard information.contentLength == length else { self.reject(.protocolViolation); return }
                    self.information = information
                case let .rejected(error, _): self.reject(error); return
                }
            }
            self.drain()
        }
    }
    func snapshot() -> Data {
        // URLSession's serial delegate has queued every append before EOF. Drain those writes
        // before terminal validation; Data shares the now-complete storage by copy-on-write.
        queue.sync { replayOffset == nil ? body : Data() }
    }
    func finish(_ outcome: DulcetPlaybackResourceLoadOutcome) {
        queue.async {
            guard self.terminal == nil else { return }
            if case let .loaded(data, information) = outcome {
                guard self.information == nil || self.information == information else {
                    self.reject(.protocolViolation); return
                }
                self.information = information
                if !self.notifiedWholeRepresentation, !self.retired, self.authority(),
                   self.start == 0, !data.isEmpty, Int64(data.count) == information.contentLength,
                   let observer = self.wholeRepresentationObserver {
                    self.notifiedWholeRepresentation = true
                    observer(data, information)
                }
            }
            self.terminal = outcome
            self.drain()
        }
    }
    private func reject(_ error: DulcetPlaybackFailure) {
        terminal = .failed(error: error, refreshReason: nil)
        primary?.cancel()
        drain()
    }
    private func drain() {
        guard !retired || terminal != nil else { return }
        if let terminal {
            switch terminal {
            case .failed, .cancelled:
                let pending = subscribers.values; subscribers.removeAll()
                for subscriber in pending { subscriber.completion(terminal) }
                return
            case .loaded: break
            }
        }
        guard let information else { return }
        guard authority() else { reject(.transport); return }
        for id in Array(subscribers.keys) {
            guard var subscriber = subscribers[id] else { continue }
            let end = min(subscriber.request.range.endInclusive + 1, information.contentLength,
                start + Int64(body.count))
            if subscriber.offset >= start, subscriber.offset < end {
                let lower = Int(subscriber.offset - start), upper = Int(end - start)
                subscriber.receive(Data(body[lower..<upper]), information)
                subscriber.offset = end
            }
            let windowDone = subscriber.offset >= min(subscriber.request.range.endInclusive + 1, information.contentLength)
            if terminal != nil || (windowDone && subscriber.offset < information.contentLength) {
                subscribers.removeValue(forKey: id)
                subscriber.completion(.loaded(data: Data(), contentInformation: information))
            } else { subscribers[id] = subscriber }
        }
    }
}

private final class ProgressivePlaybackSubscription: DulcetPlaybackResourceLoadOperation, @unchecked Sendable {
    private let lock = NSLock()
    private var action: (@Sendable () -> Void)?
    init(_ action: @escaping @Sendable () -> Void) { self.action = action }
    func cancel() { lock.lock(); let action = action; self.action = nil; lock.unlock(); action?() }
}

/// Translates AVFoundation range requests into bounded, validated resource loads.
enum DulcetPlaybackResourceLoaderTraceEvent: Sendable {
    case started(
        requestID: Int,
        requestedOffset: Int64,
        requestedLength: Int64,
        requestsToEnd: Bool,
        requiresAudioSignature: Bool
    )
    case rangeRequested(requestID: Int, range: DulcetPlaybackByteRange)
    case contentInformationPublished(requestID: Int)
    case responded(requestID: Int, byteCount: Int)
    case finished(requestID: Int)
    case cancelled(requestID: Int)
    case failed(requestID: Int, failure: DulcetPlaybackFailure)
}

/// What the last range showed of the link: every range is a trip of its own, often on a new connection, and then the
/// bytes come.
struct DulcetPlaybackLink: Equatable, Sendable {
    let wait: TimeInterval
    let secondsPerByte: TimeInterval
    func seconds(for bytes: Int64) -> TimeInterval { wait + Double(bytes) * secondsPerByte }
}

/// How much one read of a song asks for (spec §12.5). A piece reaches the player only once all of it
/// is here, so the first piece at a new place is small and is soon heard on a slow link. Every piece
/// costs a trip of its own, so the pieces after it grow where that keeps nobody waiting, and
/// none is too small to carry the song.
struct DulcetPlaybackPieces: Equatable, Sendable {
    static let first: Int64 = 128 * 1024
    static let largest: Int64 = 1024 * 1024
    private static let sizes: [Int64] = [128, 192, 256, 384, 512, 768, 1024].map { $0 * 1024 }
    /// A piece that is here sooner than this costs no noticeable wait.
    static let quick: TimeInterval = 1.5
    /// Of the song handed over, this much doesn't count as music to come: the player pauses before the
    /// last of it, and how far it has played is known only every half second.
    static let reserve: TimeInterval = 2

    /// A size that carries the song isn't worth more silence than this beyond what a middle one brings.
    static let longestSilence: TimeInterval = 15

    /// The first piece at a new place: four seconds of music, or the next one comes too late on a slow
    /// link. That is more than ``first`` only above 262 kbit/s, and never more than twice as much.
    static func first(bytesPerSecond: Double) -> Int64 {
        min(max(first, Int64(4 * bytesPerSecond / 65_536) * 65_536 + 65_536), 2 * first)
    }

    /// The smallest piece that lasts as long as fetching it takes; smaller ones leave the song a little
    /// further behind each time. Where none does, or the way there is too long a silence, a middle one:
    /// gaps can't be avoided then, only spread.
    static func least(bytesPerSecond: Double, link: DulcetPlaybackLink, lead: TimeInterval) -> Int64 {
        let middle = 2 * first
        func silence(_ length: Int64) -> TimeInterval { max(0, link.seconds(for: length) - lead) }
        guard let carries = sizes.first(where: { Double($0) / bytesPerSecond >= link.seconds(for: $0) }),
              silence(carries) - silence(middle) <= longestSilence else { return middle }
        return carries
    }

    /// The piece after one of `length` bytes.
    /// - Parameters:
    ///   - bytesPerSecond: how fast the song is played; nil for one that is only being prepared, or
    ///     whose duration isn't known yet.
    ///   - lead: seconds until the listener has heard everything handed over; 0 before the music is on.
    ///   - unheard: the listener waits for the song's first sound, and the first piece behind the opening
    ///     or at another place did not bring it. A large cover comes first, and small pieces would only
    ///     make it take longer.
    static func next(after length: Int64, link: DulcetPlaybackLink?, bytesPerSecond: Double?, lead: TimeInterval,
                     fromTheTop: Bool, unheard: Bool = false) -> Int64 {
        let doubled = unheard ? min(largest, length * 2) : first
        guard let link else { return doubled }
        // The song's own data can start behind a large cover: a quick link fetches that in one go.
        let most = fromTheTop ? largest : min(largest, length * 2)
        let bearable = max(quick, lead - reserve)
        let grown = sizes.last { $0 <= most && link.seconds(for: $0) <= bearable } ?? first
        return max(doubled, grown, bytesPerSecond.map { least(bytesPerSecond: $0, link: link, lead: lead) } ?? first)
    }
}

/// How a song begins when its sound goes to CarPlay or an AirPlay speaker (spec §12.5). That output takes music in by
/// blocks of two seconds. It starts at once when it finds three of them. With fewer it swallows each one as it comes, and
/// starts only when it has fourteen seconds. So the player gets enough to open the song, and then nothing until three
/// blocks are here.
public enum DulcetPlaybackLot {
    static let block: TimeInterval = 2, opening: TimeInterval = 1
    public static let whole: TimeInterval = 6.5
}

/// What is known of the one who listens to a song.
struct DulcetPlaybackListening: Equatable, Sendable {
    /// It is the song to be heard, not one being prepared.
    var isAudible = false
    /// Of the whole song; nil while it isn't known, and while the song is only being prepared.
    var duration: TimeInterval?
    /// Seconds of the song that were heard, and how fast it is played.
    var played: TimeInterval = 0
    var rate = 1.0
    var jumps = 0
}

/// How long the listener has with what one request of the player has handed over.
struct DulcetPlaybackLead: Sendable {
    /// What had been heard at the second piece, and at the first one after more was, with its place.
    private var playedBefore: TimeInterval?
    private var from: (offset: Int64, played: TimeInterval)?
    private var jumps = 0

    /// Counted from the first piece asked for with the music on. What was handed over before that can be a
    /// cover, and at a new place the player still has to get there. A jump begins the count afresh: it can
    /// lead over much of what was handed over.
    mutating func seconds(at offset: Int64, bytesPerSecond: Double?, _ listening: DulcetPlaybackListening) -> TimeInterval {
        if jumps != listening.jumps { self = Self(); jumps = listening.jumps }
        if from == nil {
            if let playedBefore, listening.played > playedBefore { from = (offset, listening.played) }
            playedBefore = playedBefore ?? listening.played
        }
        guard let bytesPerSecond, let from else { return 0 }
        return Double(offset - from.offset) / bytesPerSecond - (listening.played - from.played) / listening.rate
    }
}

/// What the link was like lately, over all songs of one engine. Only what really came over the network
/// counts, timed where it was read: bytes from memory say nothing about the link.
final class DulcetPlaybackLinkPace: @unchecked Sendable {
    private static let staysTrueFor: Duration = .seconds(60)
    /// A smaller range is nearly all waiting.
    private static let least: Int64 = 64 * 1024
    private let lock = NSLock()
    private var last: (link: DulcetPlaybackLink, at: ContinuousClock.Instant)?
    /// When this network came. What was asked for before that says nothing about it.
    private var changedAt: ContinuousClock.Instant?
    private let now: @Sendable () -> ContinuousClock.Instant

    init(now: @escaping @Sendable () -> ContinuousClock.Instant = { .now }) { self.now = now }

    func note(_ timing: DulcetPlaybackTransferTiming) {
        guard timing.bytes >= Self.least, timing.wait >= 0, timing.total >= timing.wait else { return }
        let link = DulcetPlaybackLink(wait: timing.wait, secondsPerByte: (timing.total - timing.wait) / Double(timing.bytes))
        let instant = now()
        lock.withLock {
            if let changedAt, instant - .seconds(timing.total) < changedAt { return }
            last = (link, instant)
        }
    }

    func networkChanged() {
        let instant = now()
        lock.withLock {
            last = nil
            changedAt = instant
        }
    }

    /// Nil when nothing came lately.
    var link: DulcetPlaybackLink? {
        let instant = now()
        return lock.withLock { last.flatMap { $0.at.duration(to: instant) < Self.staysTrueFor ? $0.link : nil } }
    }

    /// The usual opening would keep the listener waiting.
    var isSlow: Bool {
        (link?.seconds(for: DulcetAVAssetResourceLoaderDelegate.initialChunkLength) ?? 0) > 2
    }
}

/// What the song that plays leaves of the link.
public enum DulcetPlaybackLinkRoom: Sendable {
    /// It has all it needs for now.
    case all
    /// It has bytes to come, on a quick link.
    case ample
    /// On a slow one, with plenty in the listener's hand; with enough for the song's own cover beside its next piece;
    /// and with less.
    case some, little, none
}

public final class DulcetAVAssetResourceLoaderDelegate: NSObject, AVAssetResourceLoaderDelegate,
    @unchecked Sendable {
    private static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "PlaybackResource")
    public static let scheme = "dulcet-stream"
    static let initialChunkLength: Int64 = 256 * 1024
    public static let maximumChunkLength: Int64 = DulcetPlaybackPieces.largest

    private let resource: any DulcetPlaybackResourceLoading
    private let attemptID: DulcetPlaybackAttemptID
    private let expectedContainer: DulcetAudioContainer
    private let traceHandler: (@Sendable (DulcetPlaybackResourceLoaderTraceEvent) -> Void)?
    let failureHandler: @Sendable (
        DulcetPlaybackAttemptID,
        DulcetPlaybackFailure,
        DulcetPlaybackSourceRefreshReason?
    ) -> Void
    private let lock = NSLock()
    private var contexts: [ObjectIdentifier: LoadingContext] = [:]
    private var contentInformation: DulcetPlaybackContentInformation?
    /// ``PaddedFLAC`` reads in pieces of its own, whatever length it is asked for.
    private let sizesPieces: Bool
    private let pace: DulcetPlaybackLinkPace
    /// The same for every read from the top, so that they share one answer.
    private var openingLength: Int64?
    /// False for a file on this device: there every piece is quick.
    private var readsNetwork = false
    private var listening = DulcetPlaybackListening()
    /// A piece of ``readOn(whole:)`` is on its way.
    private var readsOn = false, readingOn: Task<Void, Never>?
    private var readAhead: PaddedFLAC.ReadAhead?
    private var hasWhole = false
    /// Up to where the player was given the song from its first byte on, without a gap.
    private var given: Int64 = 0
    /// How far ``readOn(whole:duration:)`` has come in a song that isn't a FLAC.
    private var ahead = PiecesAhead()
    /// How long the song is, while it is to begin in one lot (``DulcetPlaybackLot``).
    private var lotOf: TimeInterval?
    private var stepsAside = false

    public var latestContentInformation: DulcetPlaybackContentInformation? {
        lock.lock()
        defer { lock.unlock() }
        return contentInformation
    }

    var hasPendingRequests: Bool {
        lock.lock()
        defer { lock.unlock() }
        return !contexts.isEmpty
    }

    var isWhole: Bool {
        lock.lock()
        defer { lock.unlock() }
        return !readsNetwork || hasWhole
    }

    public init(
        resource: any DulcetPlaybackResourceLoading,
        attemptID: DulcetPlaybackAttemptID,
        expectedContainer: DulcetAudioContainer,
        failureHandler: @escaping @Sendable (
            DulcetPlaybackAttemptID,
            DulcetPlaybackFailure,
            DulcetPlaybackSourceRefreshReason?
        ) -> Void
    ) {
        self.resource = resource
        self.attemptID = attemptID
        self.expectedContainer = expectedContainer
        self.traceHandler = nil
        self.pace = DulcetPlaybackLinkPace()
        self.sizesPieces = Self.takesAnyPiece(resource)
        self.failureHandler = failureHandler
        super.init()
        readsNetwork = resource.observeTransfers { [pace] in pace.note($0) }
    }

    init(
        resource: any DulcetPlaybackResourceLoading,
        attemptID: DulcetPlaybackAttemptID,
        expectedContainer: DulcetAudioContainer,
        pace: DulcetPlaybackLinkPace = DulcetPlaybackLinkPace(),
        traceHandler: (@Sendable (DulcetPlaybackResourceLoaderTraceEvent) -> Void)?,
        failureHandler: @escaping @Sendable (
            DulcetPlaybackAttemptID,
            DulcetPlaybackFailure,
            DulcetPlaybackSourceRefreshReason?
        ) -> Void
    ) {
        self.resource = resource
        self.attemptID = attemptID
        self.expectedContainer = expectedContainer
        self.traceHandler = traceHandler
        self.pace = pace
        self.sizesPieces = Self.takesAnyPiece(resource)
        self.failureHandler = failureHandler
        super.init()
        readsNetwork = resource.observeTransfers { [pace] in pace.note($0) }
    }

    private static func takesAnyPiece(_ resource: any DulcetPlaybackResourceLoading) -> Bool {
        !(resource is PaddedFLAC) &&
            (resource as? any DulcetProgressivePlaybackResourceLoading)?.loadsWholeRepresentationProgressively != true
    }

    /// The song is the one to be heard, this long if that is known, and at this speed. Never said of one
    /// only being prepared.
    func noteAudible(duration: TimeInterval?, rate: Double) {
        lock.withLock {
            listening.isAudible = true
            if let duration, duration.isFinite, duration > 0 { listening.duration = duration }
        }
        noteRate(rate)
    }

    func noteRate(_ rate: Double) {
        guard rate > 0 else { return }
        lock.withLock { listening.rate = rate }
    }

    /// So much more of it was heard. A stall adds nothing, and neither does the way to a new place.
    func notePlayed(_ seconds: TimeInterval) {
        guard seconds > 0 else { return }
        lock.withLock { listening.played += seconds }
    }

    /// The listener goes to another place, which may lie in what was handed over already.
    func noteJump() { lock.withLock { listening.jumps += 1 } }

    /// Nil: the song runs, or plays elsewhere, and the player gets everything as it comes.
    func beginInOneLot(of duration: TimeInterval?) {
        guard lock.withLock({ defer { lotOf = duration }; return lotOf != nil }), duration == nil else { return }
        replies.withLock { lock.withLock { Array(contexts.values) }.forEach { handOver($0) } }
    }

    /// What the player may have of a request while its lot is on the way, and where that ends. Nil: everything.
    private func lot(_ context: LoadingContext) -> (opening: Int64, end: Int64)? {
        let (duration, length) = lock.withLock { (lotOf, contentInformation?.contentLength) }
        guard let duration, duration > 0, let length, length > 0 else { return nil }
        let perSecond = Double(length) / duration, start = context.startOffset + context.tagLength
        guard Double(context.handedOffset - start) < DulcetPlaybackLot.block * perSecond else { return nil }
        let end = min(length, start + Int64(DulcetPlaybackLot.whole * perSecond))
        return context.nextOffset < end ? (start + Int64(DulcetPlaybackLot.opening * perSecond), end) : nil
    }

    private func hand(_ data: Data, to context: LoadingContext) {
        if context.nextOffset == 0 { context.tagLength = Self.tagLength(data) }
        context.gathered.append(data)
        context.nextOffset += Int64(data.count)
        context.requiresAudioSignature = false
        handOver(context, upTo: lot(context)?.opening)
    }

    private func handOver(_ context: LoadingContext, upTo end: Int64? = nil) {
        let count = min(context.gathered.count, max(0, Int((end ?? .max) - context.handedOffset)))
        guard count > 0 else { return }
        let data = context.gathered.prefix(count)
        context.gathered = Data(context.gathered.dropFirst(count))
        context.loadingRequest.dataRequest?.respond(with: data)
        lock.withLock {
            guard context.startOffset <= given else { return }
            given = max(given, context.handedOffset)
            if let length = context.contentInformation?.contentLength, length > 0, given >= length { hasWhole = true }
        }
        traceHandler?(.responded(requestID: context.requestID, byteCount: count))
    }

    /// An MP3's tag, with its cover, comes before the music.
    static func tagLength(_ data: Data) -> Int64 {
        let head = Array(data.prefix(10))
        guard head.count == 10, head.starts(with: "ID3".utf8) else { return 0 }
        return 10 + head[6...].reduce(0) { $0 << 7 | Int64($1 & 127) }
    }

    func setHeld(_ held: Bool, interrupting: Bool = false) {
        resource.holdTransfers(held, interrupting: interrupting)
    }

    /// The player has asked for the song, and nothing of it is here yet.
    var awaitsFirstBytes: Bool { hasPendingRequests && lock.withLock { contentInformation == nil } }

    /// The beginning of the song behind it gets the link for itself, and this one asks for no further piece as long.
    /// Not `setHeld`: that one belongs to whoever reads this song ahead.
    func stepAside(_ aside: Bool) {
        let waiting = lock.withLock { () -> [LoadingContext] in
            stepsAside = aside
            guard !aside else { return [] }
            return contexts.values.filter { context in defer { context.isAside = false }; return context.isAside }
        }
        for context in waiting { replies.withLock { if owns(context) { loadNextChunk(context) } } }
    }

    /// The song has all it needs from the link for now, or the link brings one like it at least twice as fast
    /// as it plays: half a megabyte is over four seconds of an ordinary FLAC.
    var leavesRoom: Bool { !hasPendingRequests || pace.link.map { $0.seconds(for: DulcetPlaybackPieces.largest / 2) < 2 } == true }

    /// Most covers of 512 pixels are smaller.
    private static let coverLength: Int64 = 64 * 1024

    /// A link nobody has seen lately counts as quick.
    func room(inHand seconds: @autoclosure () -> TimeInterval) -> DulcetPlaybackLinkRoom {
        guard hasPendingRequests else { return .all }
        guard !leavesRoom, let link = pace.link else { return .ample }
        let piece = lock.withLock { contexts.values.map(\.pieceLength).max() } ?? 0
        let spare = seconds() - DulcetPlaybackPieces.reserve
        if spare >= link.seconds(for: max(DulcetPlaybackPieces.largest / 2, piece)) { return .some }
        return spare >= link.seconds(for: piece) + link.seconds(for: Self.coverLength) ? .little : .none
    }

    /// The player asks for a song's first bytes only 0.2 to 0.5 s after it was given the song. They are on their way by
    /// then, and it joins that read.
    func begin() {
        let request = DulcetPlaybackResourceLoadRequest(range: .init(start: 0, endInclusive: 1), requiresAudioSignature: true)
        if resource is PaddedFLAC {
            _ = resource.load(request) { _ in }
        } else if let song = resource as? any DulcetProgressivePlaybackResourceLoading, song.loadsWholeRepresentationProgressively {
            _ = song.loadProgressively(request, receive: { _, _ in }, completion: { _ in })
        }
    }

    /// The song prepared here gets the next piece of its beginning, and once that is here of the rest, if the link is
    /// free for the `whole` song. A file on this device is whole.
    func readOn(whole wanted: Bool, duration: TimeInterval?) {
        guard resource is PaddedFLAC else { return readOnUnasked(whole: wanted, duration: duration) }
        guard latestContentInformation != nil, let song = resource as? PaddedFLAC,
              let whole = lock.withLock({ () -> Bool? in
                  guard !readsOn, !hasWhole else { return nil }
                  if let readAhead {
                      guard case .beginning = readAhead, wanted, readsNetwork else { return nil }
                  }
                  readsOn = true
                  return readAhead != nil
              }) else { return }
        let reading = Task { [weak self] in
            let ended = await song.readOn(whole: whole)
            guard let self else { return }
            lock.withLock {
                (readsOn, readingOn) = (false, nil)
                guard let ended, !Task.isCancelled else { return }
                readAhead = ended
                if case .whole = ended { hasWhole = true }
            }
            guard !Task.isCancelled else { return }
            if case .whole = ended { Self.log.notice("next song read ahead, memory=\(Self.megabytes, privacy: .public) MB") }
            if case let .failed(error, reason) = ended { failureHandler(attemptID, error, reason) }
        }
        lock.withLock { if readsOn { readingOn = reading } }
    }

    /// The same for any other song. Behind an MP3 the player reads on in it by itself, and is left to it. Behind a FLAC it
    /// asks for three seconds of it, and for nothing more until its turn has come.
    private func readOnUnasked(whole: Bool, duration: TimeInterval?) {
        let next = lock.withLock { () -> DulcetPlaybackByteRange? in
            guard readsNetwork, ahead.comes == nil, !ahead.isOver, let contentInformation,
                  contentInformation.supportsByteRanges else { return nil }
            let length = contentInformation.contentLength
            let beginning = duration.map { $0 > 0 ? Int64(30 * Double(length) / $0) : 0 } ?? 0
            // As much at a time as of a FLAC, so that the link is judged anew as often.
            ahead.until = min(length, whole ? Int64(PaddedFLAC.mostWhole) : beginning, here + DulcetPlaybackPieces.largest / 2)
            return nextPiece()
        }
        if let next { bring(next) }
    }

    /// Up to where the song is here without a gap. Like ``nextPiece()`` only under the lock.
    private var here: Int64 { max(given, ahead.pieces.last.map { $0.start + Int64($0.data.count) } ?? 0) }

    /// Not while the player reads by itself, or before it had its first look at the song. Short ones, for its turn may
    /// come in the middle of one.
    private func nextPiece() -> DulcetPlaybackByteRange? {
        guard contexts.isEmpty, given >= 16 * 1024, here < ahead.until else { return nil }
        ahead.comes = .init(start: here, endInclusive: min(ahead.until, here + 128 * 1024) - 1)
        return ahead.comes
    }

    private func bring(_ range: DulcetPlaybackByteRange) {
        let request = DulcetPlaybackResourceLoadRequest(range: range, requiresAudioSignature: false)
        // Some answers hand their bytes over on the way, and none at the end.
        let came = OSAllocatedUnfairLock(initialState: Data())
        let ended: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { [weak self] outcome in
            if case let .loaded(data, information) = outcome, data.isEmpty {
                self?.brought(range, .loaded(data: came.withLock { $0 }, contentInformation: information))
            } else { self?.brought(range, outcome) }
        }
        let operation = (resource as? any DulcetProgressivePlaybackResourceLoading)?
            .loadProgressively(request, receive: { data, _ in came.withLock { $0.append(data) } }, completion: ended)
            ?? resource.load(request, completion: ended)
        lock.withLock { if ahead.comes == range { ahead.operation = operation } }
    }

    private func brought(_ range: DulcetPlaybackByteRange, _ outcome: DulcetPlaybackResourceLoadOutcome) {
        replies.lock()
        defer { replies.unlock() }
        let (next, waiting, isUnheard) = lock.withLock { () -> (DulcetPlaybackByteRange?, [LoadingContext], Bool) in
            guard ahead.comes == range else { return (nil, [], false) }
            (ahead.comes, ahead.operation) = (nil, nil)
            // It may be less than was asked for.
            if case let .loaded(data, information) = outcome, !data.isEmpty, Int64(data.count) <= range.length,
               information == contentInformation {
                ahead.pieces.append((range.start, data))
                hasWhole = hasWhole || here >= information.contentLength
            } else { ahead.isOver = true }
            let waiting = contexts.values.filter { context in defer { context.awaitsPiece = false }; return context.awaitsPiece }
            return (ahead.isOver ? nil : nextPiece(), waiting, !listening.isAudible)
        }
        for context in waiting where owns(context) { loadNextChunk(context) }
        if let next { bring(next) }
        // As with a FLAC: a refusal ends the resource. Once the song sounds, its own read finds that out.
        if case let .failed(error, reason) = outcome, isUnheard { failureHandler(attemptID, error, reason) }
    }

    /// What is here goes to the player at once, and for a piece that is on its way it waits. False: ask for the next one.
    private func takesFromAhead(_ context: LoadingContext) -> Bool {
        replies.lock()
        defer { replies.unlock() }
        while owns(context) {
            let at = context.nextOffset
            let (piece, information) = lock.withLock { () -> (Data?, DulcetPlaybackContentInformation?) in
                guard let hit = ahead.pieces.last(where: { $0.start <= at && at < $0.start + Int64($0.data.count) }) else {
                    context.awaitsPiece = ahead.comes.map { $0.start <= at && at <= $0.endInclusive } == true
                    return (nil, nil)
                }
                let wanted = context.requestsToEnd ? Int64.max : max(0, context.requestedEndExclusive - at)
                return (hit.data.dropFirst(Int(at - hit.start)).prefix(Int(min(Int64(hit.data.count), wanted))), contentInformation)
            }
            guard let piece, let information else { return context.awaitsPiece }
            if context.contentInformation == nil {
                context.contentInformation = information
                fillContentInformation(context.loadingRequest, with: information)
                traceHandler?(.contentInformationPublished(requestID: context.requestID))
            }
            hand(Data(piece), to: context)
            if context.nextOffset >= information.contentLength ||
                (!context.requestsToEnd && context.nextOffset >= context.requestedEndExclusive) { complete(context) }
        }
        return true
    }

    /// What the app holds, as the system counts it against its limit.
    private static var megabytes: Int {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
        let result = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count) }
        }
        return result == KERN_SUCCESS ? Int(info.phys_footprint >> 20) : 0
    }

    // Only after detach. Old replies no longer own a context. Answers whether a read was refused
    // since the last decoder: AVFoundation then fails the opening of that whole asset, for every
    // item made from it, so the next decoder needs its own.
    func admitNewDecoder() -> Bool {
        replies.withLock {
            defer { refusedRead = false }
            retired = false
            return refusedRead
        }
    }

    // A media-service removal RPC may be waiting for our reply. Drain on
    // the engine queue before touching the player. Cancelling the underlying
    // transfer alone does not finish AVFoundation's loading request.
    private let replies = NSRecursiveLock()
    private var retired = false
    private var refusedRead = false

    func drain() {
        replies.lock()
        retired = true
        let (pending, reading, piece) = lock.withLock {
            defer {
                contexts.removeAll()
                (ahead.comes, ahead.operation) = (nil, nil)
            }
            return (Array(contexts.values), readingOn, ahead.operation)
        }
        // Another song may need the link now.
        reading?.cancel()
        piece?.cancel()
        if !pending.isEmpty { refusedRead = true }
        for context in pending {
            context.loadingRequest.finishLoading(with: URLError(.cancelled))
            traceHandler?(.cancelled(requestID: context.requestID))
        }
        replies.unlock()
        for context in pending { context.cancel() }
    }

    deinit { drain() }

    public func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        guard loadingRequest.request.url?.scheme == Self.scheme else { return false }
        guard let dataRequest = loadingRequest.dataRequest else {
            finish(
                loadingRequest,
                failure: .protocolViolation,
                refreshReason: nil
            )
            return true
        }
        let requestedOffset = max(
            0,
            dataRequest.currentOffset > 0 ? dataRequest.currentOffset : dataRequest.requestedOffset
        )
        let requestedLength = max(1, Int64(dataRequest.requestedLength))
        let context = LoadingContext(
            loadingRequest: loadingRequest,
            nextOffset: requestedOffset,
            requestedEndExclusive: requestedOffset + requestedLength,
            requestsToEnd: dataRequest.requestsAllDataToEndOfResource,
            requiresAudioSignature: requestedOffset == 0
        )
        replies.lock()
        if retired {
            refusedRead = true
            replies.unlock()
            loadingRequest.finishLoading(with: URLError(.cancelled))
            return true
        }
        setContext(context, for: loadingRequest)
        replies.unlock()
        traceHandler?(.started(
            requestID: context.requestID,
            requestedOffset: requestedOffset,
            requestedLength: requestedLength,
            requestsToEnd: dataRequest.requestsAllDataToEndOfResource,
            requiresAudioSignature: requestedOffset == 0
        ))
        loadNextChunk(context)
        return true
    }

    public func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        didCancel loadingRequest: AVAssetResourceLoadingRequest
    ) {
        guard let context = removeContext(for: loadingRequest) else { return }
        context.cancel()
        traceHandler?(.cancelled(requestID: context.requestID))
    }

    /// The signature probe can outgrow AVFoundation's tiny initial header request. Once the
    /// signature is checked, larger bounded reads amortize the strict transport's connections.
    static func nextRange(
        offset: Int64,
        requestedEndExclusive: Int64,
        requestsToEnd: Bool,
        requiresAudioSignature: Bool,
        contentLength: Int64?,
        pieceLength: Int64 = maximumChunkLength
    ) -> DulcetPlaybackByteRange? {
        let desiredEndExclusive: Int64
        if let contentLength {
            desiredEndExclusive = requestsToEnd
                ? contentLength
                : min(requestedEndExclusive, contentLength)
        } else {
            desiredEndExclusive = requestedEndExclusive
        }
        guard offset < desiredEndExclusive else { return nil }
        let maximumLength = requiresAudioSignature ? min(initialChunkLength, pieceLength) : pieceLength
        let boundedEndExclusive = requiresAudioSignature
            ? contentLength ?? Int64.max
            : desiredEndExclusive
        let length = min(maximumLength, boundedEndExclusive - offset)
        return DulcetPlaybackByteRange(start: offset, endInclusive: offset + length - 1)
    }

    private func loadNextChunk(_ context: LoadingContext) {
        guard !context.isCancelled, !takesFromAhead(context),
              !lock.withLock({ context.isAside = stepsAside; return stepsAside }) else { return }
        if sizesPieces { size(context) }
        guard let range = Self.nextRange(
            offset: context.nextOffset,
            requestedEndExclusive: context.requestedEndExclusive,
            requestsToEnd: context.requestsToEnd,
            requiresAudioSignature: context.requiresAudioSignature,
            contentLength: context.contentInformation?.contentLength,
            pieceLength: (context.requiresAudioSignature ? nil : lot(context)).map { min($0.end - context.nextOffset, Self.maximumChunkLength) } ?? context.pieceLength
        ) else {
            complete(context)
            return
        }
        traceHandler?(.rangeRequested(requestID: context.requestID, range: range))
        if let progressive = resource as? any DulcetProgressivePlaybackResourceLoading {
            loadProgressively(context, range: range, resource: progressive)
            return
        }
        let generation = context.beginLoad()
        let operation = resource.load(
            DulcetPlaybackResourceLoadRequest(
                range: range,
                requiresAudioSignature: context.requiresAudioSignature
            )
        ) { [weak self, weak context] outcome in
            guard let self, let context else { return }
            self.replies.lock()
            defer { self.replies.unlock() }
            guard self.owns(context) else { return }
            switch outcome {
            case .cancelled:
                let removed = self.removeContext(for: context.loadingRequest)
                context.cancel()
                if removed != nil {
                    context.loadingRequest.finishLoading(with: URLError(.cancelled))
                    self.traceHandler?(.cancelled(requestID: context.requestID))
                }
            case let .failed(error, refreshReason):
                self.finish(context.loadingRequest, failure: error, refreshReason: refreshReason)
            case let .loaded(data, information):
                // A body longer than the chunk is accepted only as the whole representation from
                // its first byte: a transcode the server has not cached honours no range and
                // answers the first read with HTTP 200 and every byte (spec §12.5), which the
                // validator has already measured as the resource's length.
                let isWholeRepresentation = range.start == 0
                    && Int64(data.count) == information.contentLength
                guard !data.isEmpty, Int64(data.count) <= range.length || isWholeRepresentation else {
                    self.finish(
                        context.loadingRequest,
                        failure: .protocolViolation,
                        refreshReason: .validationFailed
                    )
                    return
                }
                if let existingInformation = context.contentInformation {
                    guard existingInformation == information else {
                        self.finish(
                            context.loadingRequest,
                            failure: .protocolViolation,
                            refreshReason: .validationFailed
                        )
                        return
                    }
                } else {
                    context.contentInformation = information
                    self.fillContentInformation(context.loadingRequest, with: information)
                    self.traceHandler?(.contentInformationPublished(requestID: context.requestID))
                }
                let responseLength = context.requestsToEnd
                    ? data.count
                    : min(
                        data.count,
                        Int(context.requestedEndExclusive - context.nextOffset)
                    )
                self.hand(data.prefix(responseLength), to: context)
                if context.nextOffset >= information.contentLength ||
                    (!context.requestsToEnd && context.nextOffset >= context.requestedEndExclusive) {
                    self.complete(context)
                } else {
                    self.loadNextChunk(context)
                }
            }
        }
        context.install(operation, generation: generation)
    }

    private func loadProgressively(_ context: LoadingContext, range: DulcetPlaybackByteRange,
        resource: any DulcetProgressivePlaybackResourceLoading) {
        let deliveryRange = resource.loadsWholeRepresentationProgressively && !context.requestsToEnd
            ? DulcetPlaybackByteRange(start: range.start,
                endInclusive: min(range.endInclusive, context.requestedEndExclusive - 1)) : range
        let generation = context.beginLoad()
        let operation = resource.loadProgressively(.init(range: deliveryRange,
            requiresAudioSignature: context.requiresAudioSignature), receive: { [weak self, weak context] data, information in
                guard let self, let context else { return }
                self.replies.lock()
                defer { self.replies.unlock() }
                guard self.owns(context) else { return }
                if let previous = context.contentInformation, previous != information {
                    self.finish(context.loadingRequest, failure: .protocolViolation, refreshReason: .validationFailed)
                    return
                }
                if context.contentInformation == nil {
                    context.contentInformation = information
                    self.fillContentInformation(context.loadingRequest, with: information)
                    self.traceHandler?(.contentInformationPublished(requestID: context.requestID))
                }
                let count = context.requestsToEnd ? data.count : min(data.count,
                    max(0, Int(context.requestedEndExclusive - context.nextOffset)))
                if count > 0 { self.hand(data.prefix(count), to: context) }
                if !context.requestsToEnd && context.nextOffset >= context.requestedEndExclusive {
                    self.complete(context)
                }
            }, completion: { [weak self, weak context] outcome in
                guard let self, let context else { return }
                self.replies.lock()
                defer { self.replies.unlock() }
                guard self.owns(context) else { return }
                switch outcome {
                case .cancelled:
                    if self.removeContext(for: context.loadingRequest) != nil {
                        context.loadingRequest.finishLoading(with: URLError(.cancelled))
                        context.cancel()
                        self.traceHandler?(.cancelled(requestID: context.requestID))
                    }
                case let .failed(error, refreshReason):
                    self.finish(context.loadingRequest, failure: error, refreshReason: refreshReason)
                case let .loaded(_, information):
                    if context.nextOffset >= information.contentLength ||
                       (!context.requestsToEnd && context.nextOffset >= context.requestedEndExclusive) {
                        self.complete(context)
                    } else { self.loadNextChunk(context) }
                }
            })
        context.install(operation, generation: generation)
    }

    /// Settles how much the next read of this context asks for.
    private func size(_ context: LoadingContext) {
        let (listening, information, readsNetwork, opening) = lock.withLock {
            (self.listening, contentInformation, self.readsNetwork, openingLength ?? 0)
        }
        guard readsNetwork else {
            context.pieceLength = context.requiresAudioSignature ? Self.initialChunkLength : DulcetPlaybackPieces.largest
            return
        }
        // At the speed it is played with, not at the one it was recorded with.
        let bytesPerSecond = listening.duration.flatMap { duration in
            information.flatMap { $0.contentLength > 0 ? listening.rate * Double($0.contentLength) / duration : nil }
        }
        if context.requiresAudioSignature {
            let length = pace.isSlow ? DulcetPlaybackPieces.first : Self.initialChunkLength
            context.pieceLength = lock.withLock {
                openingLength = openingLength ?? length
                return openingLength ?? length
            }
            return
        }
        guard context.nextOffset > context.startOffset else {
            context.pieceLength = bytesPerSecond.map(DulcetPlaybackPieces.first(bytesPerSecond:)) ?? DulcetPlaybackPieces.first
            return
        }
        let lead = context.lead.seconds(at: context.nextOffset, bytesPerSecond: bytesPerSecond, listening)
        // An M4A's index, with its cover, can be at the end, and the player asks for it there.
        let isOpening = listening.jumps == 0 && listening.played == 0 && context.nextOffset > opening
        context.pieceLength = DulcetPlaybackPieces.next(after: context.pieceLength, link: pace.link,
            bytesPerSecond: bytesPerSecond, lead: lead, fromTheTop: context.startOffset == 0,
            unheard: listening.isAudible && isOpening)
    }

    private func fillContentInformation(
        _ loadingRequest: AVAssetResourceLoadingRequest,
        with information: DulcetPlaybackContentInformation
    ) {
        lock.lock()
        let isFirst = contentInformation == nil
        contentInformation = information
        lock.unlock()
        // Before this a slow start is the server's or the network's; after it, the player's.
        if isFirst { Self.log.notice("start stage first bytes") }
        guard let target = loadingRequest.contentInformationRequest else { return }
        target.contentType = (information.container ?? expectedContainer).uniformTypeIdentifier
        target.contentLength = information.contentLength
        target.isByteRangeAccessSupported = information.supportsByteRanges
    }

    private func complete(_ context: LoadingContext) {
        guard removeContext(for: context.loadingRequest) != nil else { return }
        handOver(context)
        context.loadingRequest.finishLoading()
        traceHandler?(.finished(requestID: context.requestID))
    }

    private func finish(
        _ loadingRequest: AVAssetResourceLoadingRequest,
        failure: DulcetPlaybackFailure,
        refreshReason: DulcetPlaybackSourceRefreshReason?
    ) {
        let context = removeContext(for: loadingRequest)
        context?.cancel()
        if let context { handOver(context) }
        failureHandler(attemptID, failure, refreshReason)
        loadingRequest.finishLoading(with: failure.resourceLoaderError)
        if let context {
            traceHandler?(.failed(requestID: context.requestID, failure: failure))
        }
    }

    private func owns(_ context: LoadingContext) -> Bool {
        lock.withLock { contexts[ObjectIdentifier(context.loadingRequest)] === context }
    }

    private func setContext(
        _ context: LoadingContext,
        for request: AVAssetResourceLoadingRequest
    ) {
        lock.lock()
        contexts[ObjectIdentifier(request)] = context
        lock.unlock()
    }

    private func removeContext(
        for request: AVAssetResourceLoadingRequest
    ) -> LoadingContext? {
        lock.lock()
        defer { lock.unlock() }
        return contexts.removeValue(forKey: ObjectIdentifier(request))
    }
}

private struct PiecesAhead {
    /// In order, and kept as long as the song.
    var pieces: [(start: Int64, data: Data)] = []
    /// The one on its way.
    var comes: DulcetPlaybackByteRange?, operation: (any DulcetPlaybackResourceLoadOperation)?
    /// Where it stops until it is asked to go on.
    var until: Int64 = 0
    var isOver = false
}

private final class LoadingContext: @unchecked Sendable {
    let loadingRequest: AVAssetResourceLoadingRequest
    let requestID: Int
    let requestedEndExclusive: Int64
    let requestsToEnd: Bool
    let startOffset: Int64
    var nextOffset: Int64
    /// Here, but not with the player yet: the last of what lies before `nextOffset`.
    var gathered = Data()
    var handedOffset: Int64 { nextOffset - Int64(gathered.count) }
    /// What comes before the music.
    var tagLength: Int64 = 0
    var requiresAudioSignature: Bool
    /// Written on one read of this request at a time, like `nextOffset`.
    var pieceLength = DulcetPlaybackPieces.largest
    var lead = DulcetPlaybackLead()
    var contentInformation: DulcetPlaybackContentInformation?
    /// Its next piece waits. Under the loader's own lock.
    var isAside = false
    /// It gets that piece from one that is being read on (``DulcetAVAssetResourceLoaderDelegate/readOn(whole:duration:)``).
    var awaitsPiece = false

    private let lock = NSLock()
    private var operation: (any DulcetPlaybackResourceLoadOperation)?
    private var cancelled = false

    init(
        loadingRequest: AVAssetResourceLoadingRequest,
        nextOffset: Int64,
        requestedEndExclusive: Int64,
        requestsToEnd: Bool,
        requiresAudioSignature: Bool
    ) {
        self.loadingRequest = loadingRequest
        self.requestID = Int(bitPattern: ObjectIdentifier(loadingRequest))
        self.startOffset = nextOffset
        self.nextOffset = nextOffset
        self.requestedEndExclusive = requestedEndExclusive
        self.requestsToEnd = requestsToEnd
        self.requiresAudioSignature = requiresAudioSignature
    }

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    // A synchronous completion can start the next read before load returns.
    private var generation = 0
    func beginLoad() -> Int { lock.withLock { generation += 1; return generation } }

    func install(_ operation: any DulcetPlaybackResourceLoadOperation, generation: Int) {
        let shouldCancel = lock.withLock {
            if self.generation == generation { self.operation = operation }
            return cancelled
        }
        if shouldCancel { operation.cancel() }
    }

    func cancel() {
        lock.lock()
        cancelled = true
        let operation = operation
        lock.unlock()
        operation?.cancel()
    }
}

private extension Duration {
    var playbackSeconds: TimeInterval {
        Double(components.seconds) + Double(components.attoseconds) / 1e18
    }
}

private extension DulcetAudioContainer {
    var uniformTypeIdentifier: String {
        let extensionName = switch self {
        case .mp3: "mp3"
        case .mp4: "m4a"
        case .wav: "wav"
        case .flac: "flac"
        case .ogg: "ogg"
        case .adtsAAC: "aac"
        case .other: ""
        }
        return UTType(filenameExtension: extensionName)?.identifier ?? UTType.audio.identifier
    }
}

private extension DulcetPlaybackFailure {
    var resourceLoaderError: NSError {
        let code = switch self {
        case .authentication: 1
        case .forbidden: 2
        case .serverBusy: 3
        case .protocolViolation: 4
        case .transport: 5
        case .tlsUntrusted: 6
        case .sourceUnavailable: 7
        case .unsupportedPlan: 8
        case .engine: 9
        case .undecodable: 10
        case .unexpectedContentType: 11
        case .unexpectedBinary: 12
        case .server: 13
        case .unrecognizedServerError: 14
        case .capabilityUnsupported: 15
        }
        return NSError(domain: "com.legitimateapps.dulcet.playback", code: code)
    }
}

/// The only conversion point for URL-bearing Foundation errors. Raw errors are never returned.
enum DulcetApplePlaybackErrorSanitizer {
    /// Reads the error and then the errors it wraps (`NSUnderlyingErrorKey`), outermost first, and
    /// classifies by the first one it recognises: one of an item's own media failures, or a URL
    /// failure. AVFoundation reports a transport failure wrapped in its own generic error, so
    /// reading only the outermost would call a lost connection the engine's. At most
    /// ``underlyingErrorDepth`` errors are read, the outermost included, so a cyclic or
    /// pathological chain still ends; past the bound, or with nothing recognised, it is `.engine`.
    /// Only the domain and code of each error are read -- never its user info's strings, which
    /// can carry the credential-bearing URL.
    static func avFoundationFailure(_ error: Error?) -> DulcetPlaybackFailure {
        var next = error as NSError?
        var read = 0
        while let nsError = next, read < underlyingErrorDepth {
            read += 1
            if nsError.domain == AVFoundationErrorDomain,
               let code = AVError.Code(rawValue: nsError.code),
               itemMediaFailures.contains(code) {
                return .undecodable
            }
            if nsError.domain == NSURLErrorDomain {
                return urlFailureCode(nsError.code)
            }
            next = nsError.userInfo[NSUnderlyingErrorKey] as? NSError
        }
        return .engine
    }

    /// How many errors ``avFoundationFailure(_:)`` reads, the outermost included.
    static let underlyingErrorDepth = 8

    /// AVFoundation's failures of an item's OWN media: it could not be parsed, recognised or
    /// decoded (spec §12.12). A decoder merely unavailable for now, a media-services reset or an
    /// interrupted operation is the system's, not the item's, and stays `.engine`.
    /// OBSERVED: an MP3 whose frames are corrupt after a valid ID3 tag becomes ready to play, then
    /// posts `AVPlayerItemFailedToPlayToEndTime` with `decodeFailed` (-11821).
    static let itemMediaFailures: Set<AVError.Code> = [
        .decodeFailed,
        .decoderNotFound,
        .fileFormatNotRecognized,
        .fileFailedToParse,
        .failedToParse,
        .undecodableMediaData,
    ]

    static func urlSessionFailure(_ error: Error?) -> DulcetPlaybackFailure {
        guard let nsError = error as NSError?, nsError.domain == NSURLErrorDomain else {
            return .transport
        }
        return urlFailureCode(nsError.code)
    }

    private static func urlFailureCode(_ rawCode: Int) -> DulcetPlaybackFailure {
        switch URLError.Code(rawValue: rawCode) {
        case .serverCertificateHasBadDate, .serverCertificateUntrusted,
             .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid,
             .clientCertificateRejected, .clientCertificateRequired,
             .secureConnectionFailed:
            return .tlsUntrusted
        case .dataLengthExceedsMaximum:
            return .protocolViolation
        default:
            return .transport
        }
    }
}
