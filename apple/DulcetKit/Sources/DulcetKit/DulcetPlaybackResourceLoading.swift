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

    public init(
        delays: [TimeInterval],
        budget: TimeInterval,
        slowAfter: TimeInterval? = nil,
        slowDelay: TimeInterval? = nil
    ) {
        precondition(delays.allSatisfy { $0.isFinite && $0 >= 0 } && budget.isFinite && budget >= 0)
        if let slowAfter, let slowDelay {
            precondition(slowAfter.isFinite && slowAfter >= 0 && slowDelay.isFinite && slowDelay >= 0)
        }
        self.delays = delays
        self.budget = budget
        self.slowAfter = slowAfter
        self.slowDelay = slowDelay
    }

    /// Nothing is asked again.
    public static let none = DulcetPlaybackTransportRetryPolicy(delays: [], budget: 0)
    /// What playback uses: quick at first so a handover is barely heard, 15 s probes through
    /// 10 minutes, 60 s probes from 10 to 30 minutes, and a hard stop at 30 minutes (while a
    /// network return or topology change wakes any waiting probe immediately).
    public static let playback = DulcetPlaybackTransportRetryPolicy(
        delays: [0.5, 1, 2, 4, 8, 15],
        budget: outageMaximumDuration,
        slowAfter: outageSlowProbeAfter,
        slowDelay: outageSlowProbeInterval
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
    /// Reports every range that came over the network, timed where it was read, before its bytes are
    /// handed over. Bytes this resource had already are never reported. False: it reads from no network.
    func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool
    /// While held, no further transfer starts, whoever inside the resource wants one. The ones under way
    /// go on, and bytes that are here already are handed out.
    func holdTransfers(_ held: Bool)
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
    func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool { false }
    func holdTransfers(_ held: Bool) {}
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
    private var isPrefetch: Bool
    private let throughputSample: (@Sendable (Double, Int64) -> Void)?
    private let delivery: DulcetPlaybackDelivery?
    /// Where a preparation leaves what it read, for a skip to its song.
    private var heldBytes: DulcetPlaybackHeldBytes?
    /// What an earlier preparation read, and whether this attempt has seen that it is still the file.
    private var keptBytes: DulcetPlaybackKeptBytes?
    private var keptIsProven = false
    private var proof: KeptBytesProof?
    private var waitingForProof: [(range: DulcetPlaybackByteRange, read: WaitingPlaybackLoadOperation)] = []
    /// The version whose kept bytes were handed out. Every later range has to be of the same one.
    private var playedVersion: DulcetPlaybackFileVersion?
    private var transferObserver: (@Sendable (DulcetPlaybackTransferTiming) -> Void)?
    private var holdsTransfers = false
    private var heldTransfers: [@Sendable () -> Void] = []
    private var rangeIdentity: DulcetPlaybackFileVersion?
    private var openingBuffer: ProgressivePlaybackBuffer?
    /// The same for an original file, whose opening read is handed out only once it is complete.
    private var openingRead: SharedOpeningRead?
    private var playbackCancelled = false
    private var openingWindowPending = true

    /// The one request that shows whether kept bytes still belong to the file.
    private final class KeptBytesProof: @unchecked Sendable {
        let range: DulcetPlaybackByteRange
        let operation = CompositePlaybackLoadOperation()
        init(_ range: DulcetPlaybackByteRange) { self.range = range }
    }
    private var progressiveBuffer: ProgressivePlaybackBuffer?
    private var wholeRepresentationObserver: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    private var terminalFailure: DulcetPlaybackResourceLoadOutcome?
    private let transportRetry: DulcetPlaybackTransportRetryPolicy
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
        isPrefetch: Bool = false,
        throughputSample: (@Sendable (Double, Int64) -> Void)? = nil,
        delivery: DulcetPlaybackDelivery? = nil,
        heldBytes: DulcetPlaybackHeldBytes? = nil,
        keptBytes: DulcetPlaybackKeptBytes? = nil,
        transportRetry: DulcetPlaybackTransportRetryPolicy = .none,
        monotonicNow: @escaping @Sendable () -> ContinuousClock.Instant = { ContinuousClock.now }
    ) {
        self.expectedContainer = expectedContainer
        self.authorizer = authorizer
        self.validator = validator
        self.redirectEvaluator = redirectEvaluator
        self.sessionConfiguration = sessionConfiguration
        self.streamsWholeResponses = streamsWholeResponses
        self.automaticMP3 = automaticMP3
        self.isPrefetch = isPrefetch
        self.throughputSample = throughputSample
        self.delivery = delivery
        self.heldBytes = streamsWholeResponses || automaticMP3 || !isPrefetch ? nil : heldBytes
        self.keptBytes = streamsWholeResponses || automaticMP3 ? nil : keptBytes
        self.transportRetry = transportRetry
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

    public func holdTransfers(_ held: Bool) {
        let released = lock.withLock { () -> [@Sendable () -> Void] in
            holdsTransfers = held
            guard !held else { return [] }
            defer { heldTransfers.removeAll() }
            return heldTransfers
        }
        guard !released.isEmpty else { return }
        // Not on the caller's queue: starting one can call back into the player.
        DispatchQueue.global(qos: .userInitiated).async { released.forEach { $0() } }
    }

    public func promoteFromPrefetch() {
        let session = lock.withLock {
            isPrefetch = false
            heldBytes = nil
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
        held.forEach { $0() }
        retries.forEach { $0.cancel() }
        // Authorizations can still be returning on another queue. Keep the session
        // valid for racing task creation, then fence resume below.
        session?.getAllTasks { $0.forEach { $0.cancel() } }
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
        if !streamsWholeResponses, request.range.start == 0, request.requiresAudioSignature {
            return loadOpening(request) { outcome in
                if case let .loaded(data, information) = outcome { receive(data, information) }
                completion(outcome)
            }
        }
        let ranged = automaticMP3 && lock.withLock { rangeIdentity != nil }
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
                    endInclusive: automaticMP3 ? 32 * 1024 - 1 :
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
                opening.install(load(request, progressive: nil) { opening.finish($0, admitted: $1?.admitted) })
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
        if progressive == nil, let waiting = waitForProof(request, resultHandler) { return waiting }
        return read(request, progressive: progressive, completion: resultHandler)
    }

    /// Kept bytes are the start of this song only while the server still has the same file. The first
    /// range behind them shows it: its answer has to name the version they came from. Until then they
    /// wait, and so does whoever asks for bytes this request is already bringing.
    private func waitForProof(_ request: DulcetPlaybackResourceLoadRequest,
                              _ completion: @escaping PlaybackLoadCompletion) -> (any DulcetPlaybackResourceLoadOperation)? {
        guard lock.withLock({ waits(request.range) }) else { return nil }
        let waiting = WaitingPlaybackLoadOperation(completion) { [weak self] completion in
            self?.read(request, progressive: nil, completion: completion)
        }
        let starts = lock.withLock { () -> KeptBytesProof? in
            // Settled in between: it goes on at once, below.
            guard let keptBytes, waits(request.range) else { return nil }
            waitingForProof.append((request.range, waiting))
            guard proof == nil else { return nil }
            let new = KeptBytesProof(keptBytes.proofRange(from: request.range.start))
            proof = new
            return new
        }
        if let starts {
            starts.operation.install(authorization: fetch(.init(range: starts.range, requiresAudioSignature: false), progressive: nil,
                head: { [weak self] in self?.proofAnswered(starts, $0, $1) },
                completion: { [weak self] in self?.proofEnded(starts, $0, $1) }))
        }
        if !lock.withLock({ waitingForProof.contains { $0.read === waiting } }) { waiting.proceed() }
        return waiting
    }

    /// Under `lock`.
    private func waits(_ range: DulcetPlaybackByteRange) -> Bool {
        guard let keptBytes else { return false }
        let isOnItsWay = proof.map { $0.range.start <= range.start && range.start <= $0.range.endInclusive } ?? false
        return isOnItsWay || !keptIsProven && keptBytes.holds(range.start)
    }

    private func proofAnswered(_ asked: KeptBytesProof, _ http: HTTPURLResponse, _ admitted: PlaybackAuthority) {
        let version = Self.version(of: http)
        let isRange = http.statusCode == 206 && Self.contentRange(http).map {
            $0.start == asked.range.start && $0.endInclusive <= asked.range.endInclusive
        } == true
        // A refusal, a busy server or an error of its own says nothing about the file.
        guard (200..<300).contains(http.statusCode) || http.statusCode == 416 else { return }
        guard isRange, admitted(), let version, lock.withLock({ keptBytes?.version == version }) else {
            forgetKeptBytes(asked)
            return
        }
        keptBytesAreProven()
    }

    private func proofEnded(_ asked: KeptBytesProof, _ outcome: DulcetPlaybackResourceLoadOutcome, _ source: PlaybackSource?) {
        lock.withLock {
            guard proof === asked else { return }
            proof = nil
            guard keptIsProven, case let .loaded(data, _) = outcome, let source else { keptBytes = nil; return }
            keptBytes = keptBytes?.adding(data, from: asked.range.start, admitted: source.route)
        }
        settleWaiting()
    }

    private func keptBytesAreProven() {
        let (kept, held) = lock.withLock { () -> (DulcetPlaybackKeptBytes?, DulcetPlaybackHeldBytes?) in
            guard let keptBytes else { return (nil, nil) }
            keptIsProven = true
            return (keptBytes, heldBytes)
        }
        if let kept { held?.keep(kept) }
        settleWaiting()
    }

    private func forgetKeptBytes(_ asked: KeptBytesProof?) {
        let running = lock.withLock { () -> KeptBytesProof? in
            guard asked == nil || proof === asked else { return nil }
            defer { proof = nil }
            keptBytes = nil
            return proof
        }
        running?.operation.cancel()
        settleWaiting()
    }

    /// Lets everyone go on who no longer has to wait: from memory, or to the server.
    private func settleWaiting() {
        let released = lock.withLock { () -> [WaitingPlaybackLoadOperation] in
            let released = waitingForProof.filter { !waits($0.range) }
            waitingForProof.removeAll { !waits($0.range) }
            return released.map(\.read)
        }
        released.forEach { $0.proceed() }
    }

    /// Kept bytes, or as many as reach up to the next kept piece from the server.
    private func read(_ request: DulcetPlaybackResourceLoadRequest, progressive: ProgressivePlaybackBuffer?,
                      completion resultHandler: @escaping PlaybackLoadCompletion) -> any DulcetPlaybackResourceLoadOperation {
        guard progressive == nil, let kept = lock.withLock({ keptIsProven ? keptBytes : nil }) else {
            return fetch(request, progressive: progressive, completion: resultHandler)
        }
        if let answer = kept.read(request.range) {
            guard answer.admitted() else {
                forgetKeptBytes(nil)
                return fetch(request, progressive: nil, completion: resultHandler)
            }
            lock.withLock { playedVersion = kept.version }
            resultHandler(answer.outcome, PlaybackSource(admitted: answer.admitted, route: answer.admitted))
            return CompositePlaybackLoadOperation()
        }
        return fetch(.init(range: kept.gap(in: request.range), requiresAudioSignature: request.requiresAudioSignature),
                     progressive: nil, completion: resultHandler)
    }

    private func fetch(_ request: DulcetPlaybackResourceLoadRequest, progressive: ProgressivePlaybackBuffer?,
                       head: PlaybackHead? = nil,
                       completion handler: @escaping PlaybackLoadCompletion) -> any DulcetPlaybackResourceLoadOperation {
        // Here only the read that won still has something to say: one that was cancelled or replaced while
        // its answer was being checked leaves nothing behind.
        let resultHandler: PlaybackLoadCompletion = { [weak self] outcome, source in
            self?.keep(outcome, source, from: request.range)
            handler(outcome, source)
        }
        // A whole progressive representation cannot be asked for again from where it broke; the
        // engine owns that next attempt (a new remainder at the confirmed position).
        guard transportRetry.budget > 0 else {
            return loadOnce(request, progressive: progressive, head: head, networkLoss: nil, completion: resultHandler)
        }
        let retryID = UUID()
        let retrying = RetryingPlaybackLoadOperation(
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
        attempt(request, progressive: progressive, head: head, retrying: retrying)
        return retrying
    }

    private func keep(_ outcome: DulcetPlaybackResourceLoadOutcome, _ source: PlaybackSource?, from range: DulcetPlaybackByteRange) {
        guard case let .loaded(data, information) = outcome, let source, Int64(data.count) <= range.length else { return }
        let held = lock.withLock { () -> DulcetPlaybackHeldBytes? in
            // The song has gone on beyond what was kept: that has done its work.
            if keptIsProven, proof == nil, let keptBytes, range.start >= keptBytes.end { self.keptBytes = nil }
            return heldBytes
        }
        guard let held, let version = source.version else { return }
        held.keep(data, from: range.start, of: version, information, admitted: source.route)
    }

    private var receivedBytes: UInt64 = 0
    public var receivedPlaybackBytes: UInt64 { lock.withLock { receivedBytes } }

    public func beginPlaybackSeek() {
        lock.withLock { rangeRequestInstants.removeAll() }
    }

    /// Wakes any byte-range read waiting out a network loss (and, on a network topology change,
    /// cancels a stalled in-flight read that has not received bytes yet so it moves to the new path
    /// immediately instead of waiting out a stale socket timeout).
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
                         head: PlaybackHead?, retrying: RetryingPlaybackLoadOperation) {
        guard let (generation, isRetryAttempt) = retrying.beginAttempt(restart: { [weak self, weak retrying] in
            guard let retrying else { return }
            guard let self else { retrying.finish(.cancelled); return }
            self.attempt(request, progressive: progressive, head: head, retrying: retrying)
        }) else { return }
        let inner = loadOnce(
            request,
            progressive: progressive,
            head: head,
            busy: { [weak retrying, transportRetry] delay in
                retrying?.waitForCapacity(after: delay, budget: transportRetry.budget, generation: generation)
            },
            isRetryAttempt: isRetryAttempt,
            isCurrent: { [weak retrying] in retrying?.isCurrent(generation: generation) == true },
            onProgress: { [weak retrying] in
                retrying?.noteProgress(generation: generation)
            },
            networkLoss: { [weak self, weak retrying] in
                guard let self, let retrying else { return true }
                switch retrying.nextDelay(self.transportRetry, generation: generation) {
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
                        self.attempt(request, progressive: progressive, head: head, retrying: retrying)
                    }
                    // `schedule` refuses only when cancelled or superseded in the window after
                    // `nextDelay`; returning `true` keeps it from setting `terminalFailure`.
                    if !scheduled && retrying.isCurrent(generation: generation) {
                        retrying.finish(.cancelled)
                    }
                    return true
                }
            },
            completion: { [weak retrying] outcome, source in
                retrying?.completeAttempt(outcome, source: source, generation: generation)
            }
        )
        retrying.install(inner, generation: generation)
    }

    private func loadOnce(
        _ request: DulcetPlaybackResourceLoadRequest,
        progressive: ProgressivePlaybackBuffer?,
        head: PlaybackHead? = nil,
        busy: (@Sendable (TimeInterval) -> Void)? = nil,
        isRetryAttempt: Bool = false,
        isCurrent: @escaping @Sendable () -> Bool = { true },
        onProgress: (@Sendable () -> Void)? = nil,
        networkLoss: (@Sendable () -> Bool)?,
        completion resultHandler: @escaping PlaybackLoadCompletion
    ) -> any DulcetPlaybackResourceLoadOperation {
        let operation = CompositePlaybackLoadOperation()
        // Only the attempt that is still wanted ends the resource, and the first end stands: one that was
        // given up or replaced meanwhile must not fail what came after it. This lock comes before an
        // operation's own.
        let retire: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { [weak self, weak operation] failure in
            guard let self else { return }
            lock.withLock {
                if terminalFailure == nil, operation?.isCancelled == false, isCurrent() { terminalFailure = failure }
            }
        }
        let settle: PlaybackLoadCompletion = { outcome, source in
            if case .failed = outcome { retire(outcome) }
            resultHandler(outcome, source)
        }
        let completion: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { settle($0, nil) }
        lock.lock()
        let refused = terminalFailure
        lock.unlock()
        if let refused { completion(refused); return operation }
        let start: @Sendable () -> Void = { [weak self] in
            guard let self, operation.starts(), !lock.withLock({ playbackCancelled }) else { completion(.cancelled); return }
            operation.install(authorization: dispatch(request, progressive: progressive, head: head, busy: busy,
                isRetryAttempt: isRetryAttempt, onProgress: onProgress, networkLoss: networkLoss, operation: operation,
                retire: retire, settle: settle))
        }
        // The one place every transfer passes: the player's reads, those a reader inside the resource makes
        // of its own accord, and the repetition of a lost one. Its authorization is asked for only when it
        // starts, so it is of the route that is current then.
        let waits = lock.withLock { () -> Bool in
            guard holdsTransfers, !playbackCancelled else { return false }
            operation.waits { completion(.cancelled) }
            heldTransfers.append(start)
            return true
        }
        if !waits { start() }
        return operation
    }

    private func dispatch(
        _ request: DulcetPlaybackResourceLoadRequest,
        progressive: ProgressivePlaybackBuffer?,
        head: PlaybackHead?,
        busy: (@Sendable (TimeInterval) -> Void)?,
        isRetryAttempt: Bool,
        onProgress: (@Sendable () -> Void)?,
        networkLoss: (@Sendable () -> Bool)?,
        operation: CompositePlaybackLoadOperation,
        retire: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void,
        settle: @escaping PlaybackLoadCompletion
    ) -> any DulcetPlaybackResourceLoadOperation {
        let completion: @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void = { settle($0, nil) }
        return authorizer.authorize(range: request.range) { [weak self, weak operation] result in
            guard let self, let operation, !operation.isCancelled else {
                completion(.cancelled)
                return
            }
            switch result {
            case let .failure(error):
                completion(.failed(error: error, refreshReason: nil))
            case let .success(authorized):
                let failTransport: @Sendable (DulcetPlaybackFailure, Error?) -> Void = { [weak self, weak operation] failure, error in
                    guard let operation, !operation.isCancelled else { completion(.cancelled); return }
                    progressive?.retire()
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
                        guard operation?.isCancelled == false else { completion(.cancelled); return }
                        if ridesOut, networkLoss?() == true { return }
                        completion(.failed(error: failure, refreshReason: nil))
                    }
                    if (failure == .transport || failure == .tlsUntrusted),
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
                let isAdmitted = Self.authority(of: authorized, in: self.redirectEvaluator)
                let admitted: PlaybackAuthority = { [weak self] in self != nil && isAdmitted() }
                progressive?.setAuthority(admitted)
                guard !self.lock.withLock({ self.playbackCancelled }) else { completion(.cancelled); return }
                var mediaRequest = authorized.request
                if let tag = self.lock.withLock({ self.rangeIdentity?.tag }) {
                    mediaRequest.setValue(tag, forHTTPHeaderField: "If-Range")
                }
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
                self.setTaskCompletion(taskIdentifier: task.taskIdentifier, prefetch: prefetch, receive: progressive.map { buffer in
                    { @Sendable data, response in
                        // A busy reply is never part of the audio representation.
                        if (response as? HTTPURLResponse)?.statusCode != 429 { buffer.append(data, response: response) }
                    }
                }, bodySnapshot: progressive.map { buffer in
                    { @Sendable in buffer.snapshot() }
                }, progress: onProgress, head: head.map { head in { @Sendable in head($0, admitted) } }, cancellation: {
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
                    let lostConnectionResponse = error.map { Self.isLostConnection($0) } == true
                        ? response as? HTTPURLResponse : nil
                    let endedShort = lostConnectionResponse.map {
                        $0.statusCode == 200 && Self.resourceTotalLength(in: $0) != nil
                    } == true && !data.isEmpty
                    // Preserve the account-level refusal, including its Retry-After, for the
                    // validator even when the refused body is cut. It cannot fail over aliases.
                    let semanticRefusal = (response as? HTTPURLResponse).map { [401, 403, 429].contains($0.statusCode) } == true
                    guard error == nil || endedShort || semanticRefusal else {
                        failTransport(Self.closedFailure(for: error), error)
                        return
                    }
                    guard let http = response as? HTTPURLResponse else {
                        completion(.failed(error: .transport, refreshReason: nil))
                        return
                    }
                    if http.statusCode == 429, let busy, !self.lock.withLock({ self.isPrefetch }) {
                        busy(TimeInterval.retryDelay(http.value(forHTTPHeaderField: "Retry-After"), now: Date(), fallback: 1))
                        return
                    }
                    guard http.statusCode != 206 || Self.resourceTotalLength(in: http) != nil else {
                        completion(.failed(
                            error: self.automaticMP3 ? .undecodable : .protocolViolation,
                            refreshReason: .validationFailed
                        ))
                        return
                    }
                    if http.statusCode != 200, let progressive {
                        self.lock.lock()
                        if self.progressiveBuffer === progressive { self.progressiveBuffer = nil }
                        self.lock.unlock()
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
                    switch self.validator.validate(
                        response: response,
                        expectedContainer: self.expectedContainer,
                        requestedRange: request.range,
                        requiresAudioSignature: request.requiresAudioSignature
                    ) {
                    case let .accepted(contentInformation):
                        guard !operation.isCancelled else { completion(.cancelled); return }
                        if http.statusCode == 206, let took {
                            self.lock.withLock { self.transferObserver }?(.init(bytes: Int64(body.count),
                                wait: took.wait, total: took.total))
                        }
                        let version = Self.version(of: http)
                        guard self.automaticMP3 else {
                            if let played = self.lock.withLock({ self.playedVersion }), played != version {
                                // What was heard so far is of another file than what comes now.
                                completion(.failed(error: .protocolViolation, refreshReason: .validationFailed))
                                return
                            }
                            settle(.loaded(data: body, contentInformation: contentInformation),
                                   PlaybackSource(admitted: admitted, route: isAdmitted, version: version))
                            return
                        }
                        guard http.statusCode == 206, let identity = version,
                              contentInformation.container == .mp3,
                              contentInformation.contentLength == identity.length else {
                            completion(.failed(error: .undecodable, refreshReason: nil))
                            return
                        }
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
                let cancelled = self.playbackCancelled
                self.lock.unlock()
                if cancelled { task.cancel() } else { task.resume() }
            }
        }
    }

    private static func authority(of authorized: DulcetPlaybackAuthorizedRequest,
                                  in evaluator: any DulcetPlaybackRedirectEvaluating) -> PlaybackAuthority {
        guard let base = authorized.routeBaseURL, let generation = authorized.routeGeneration,
              let scoped = evaluator as? any DulcetPlaybackScopedRedirectEvaluating else { return { true } }
        return { scoped.isCurrent(routeBaseURL: base, routeGeneration: generation) }
    }

    deinit {
        lock.lock()
        let session = initializedSession
        initializedSession = nil
        let transfers = Array(transfersByTask.values)
        let retries = Array(activeRetries.values)
        let held = heldTransfers
        heldTransfers.removeAll()
        let waiting = waitingForProof
        waitingForProof.removeAll()
        transfersByTask.removeAll()
        redirectsByTask.removeAll()
        routeBasesByTask.removeAll()
        routeGenerationsByTask.removeAll()
        lock.unlock()
        // Never construct a session from deinit: its delegate must be a living object. The
        // proxy also lets an already used resource release without a session/delegate cycle.
        session?.invalidateAndCancel()
        held.forEach { $0() }
        for read in waiting { read.read.cancel() }
        for retry in retries { retry.cancel() }
        for transfer in transfers { transfer.cancellation() }
    }

    private static func strongTag(_ response: HTTPURLResponse) -> String? {
        guard let tag = response.value(forHTTPHeaderField: "ETag"), tag.utf8.count >= 2,
              tag.first == "\"", tag.last == "\"",
              tag.utf8.dropFirst().dropLast().allSatisfy({ $0 == 33 || (35...126).contains($0) || $0 >= 128 })
        else { return nil }
        return tag
    }

    /// Which version of the file these bytes are of. Only a strong tag says so: a weak one also fits a
    /// file that merely means the same.
    private static func version(of response: HTTPURLResponse) -> DulcetPlaybackFileVersion? {
        guard let tag = strongTag(response), let length = resourceTotalLength(in: response) else { return nil }
        return DulcetPlaybackFileVersion(tag: tag, length: length)
    }

    private static func contentRange(_ response: HTTPURLResponse) -> DulcetPlaybackByteRange? {
        guard let match = response.value(forHTTPHeaderField: "Content-Range")?.wholeMatch(of: #/bytes (\d+)-(\d+)\/\d+/#),
              let start = Int64(match.1), let end = Int64(match.2), end >= start else { return nil }
        return DulcetPlaybackByteRange(start: start, endInclusive: end)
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
        receive: (@Sendable (Data, URLResponse?) -> Void)? = nil,
        bodySnapshot: (@Sendable () -> Data)? = nil,
        progress: (@Sendable () -> Void)? = nil,
        head: (@Sendable (HTTPURLResponse) -> Void)? = nil,
        cancellation: @escaping @Sendable () -> Void,
        _ completion: @escaping PlaybackTransfer.Completion
    ) {
        let now = monotonicNow()
        lock.lock()
        transfersByTask[taskIdentifier] = PlaybackTransfer(completion: completion, cancellation: cancellation,
            receive: receive, bodySnapshot: bodySnapshot, progress: progress, head: head, startedAt: now)
        // A promoted item may still have a low-priority task in flight.
        transfersByTask[taskIdentifier]?.measuresSpeed = !prefetch
        lock.unlock()
    }

    fileprivate func receive(_ response: URLResponse, taskIdentifier: Int) {
        let now = monotonicNow()
        lock.lock()
        transfersByTask[taskIdentifier]?.response = response
        transfersByTask[taskIdentifier]?.answeredAt = now
        let progress = transfersByTask[taskIdentifier]?.progress
        let head = transfersByTask[taskIdentifier]?.head
        lock.unlock()
        progress?()
        if let http = response as? HTTPURLResponse { head?(http) }
    }

    fileprivate func append(_ data: Data, taskIdentifier: Int) {
        lock.lock()
        if transfersByTask[taskIdentifier] != nil { receivedBytes &+= UInt64(data.count) }
        let http = transfersByTask[taskIdentifier]?.response as? HTTPURLResponse
        let measuring = throughputSample != nil && !playbackCancelled && transfersByTask[taskIdentifier]?.measuresSpeed == true &&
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
        progress?()
        receive?(data, response)
    }

    fileprivate func completeTransfer(_ task: URLSessionTask, error: Error?) {
        let now = monotonicNow()
        lock.lock()
        let transfer = transfersByTask.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        transfer?.completion(transfer?.completedBody ?? Data(), transfer?.response ?? task.response, error, transfer?.took(until: now))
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
    private(set) var body = Data()
    var response: URLResponse?
    typealias Took = (wait: TimeInterval, total: TimeInterval)
    typealias Completion = @Sendable (Data, URLResponse?, Error?, Took?) -> Void
    let completion: Completion
    let cancellation: @Sendable () -> Void
    let receive: (@Sendable (Data, URLResponse?) -> Void)?
    let bodySnapshot: (@Sendable () -> Data)?
    let progress: (@Sendable () -> Void)?
    let head: (@Sendable (HTTPURLResponse) -> Void)?
    private let startedAt: ContinuousClock.Instant
    var answeredAt: ContinuousClock.Instant?
    /// False once a pause or another network fell into it.
    var isTimed = true

    /// How long the whole range took, however small or quick it was.
    func took(until end: ContinuousClock.Instant) -> Took? {
        guard isTimed, let answeredAt else { return nil }
        return (startedAt.duration(to: answeredAt).playbackSeconds, startedAt.duration(to: end).playbackSeconds)
    }

    init(completion: @escaping Completion,
        cancellation: @escaping @Sendable () -> Void,
        receive: (@Sendable (Data, URLResponse?) -> Void)?,
        bodySnapshot: (@Sendable () -> Data)? = nil,
        progress: (@Sendable () -> Void)? = nil,
        head: (@Sendable (HTTPURLResponse) -> Void)? = nil,
        startedAt: ContinuousClock.Instant = .now) {
        self.head = head; self.startedAt = startedAt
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

/// URLSession retains its delegate until invalidation completes. The delegate must not retain
/// the resource which owns that session, including while a cancelled task is being torn down.
private final class PlaybackSessionDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private weak var owner: DulcetURLSessionPlaybackResource?

    init(owner: DulcetURLSessionPlaybackResource) { self.owner = owner }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
        completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        guard let owner else { completionHandler(.cancel); return }
        owner.receive(response, taskIdentifier: dataTask.taskIdentifier)
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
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
        append(data, taskIdentifier: dataTask.taskIdentifier)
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
            completionHandler(request)
        case let .followStrippingQueryItems(names):
            guard let sanitized = request.removingQueryItems(named: names) else {
                task.cancel()
                completionHandler(nil)
                return
            }
            setRedirectCount(redirects + 1, taskIdentifier: task.taskIdentifier)
            completionHandler(sanitized)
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

private final class CompositePlaybackLoadOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    private let lock = NSLock()
    private var authorization: (any DulcetPlaybackResourceLoadOperation)?
    private var task: URLSessionTask?
    private var cancelled = false
    private var whileWaiting: (@Sendable () -> Void)?

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    /// Its transfer hasn't begun. Cancelled before that, it ends at once with `cancellation`.
    func waits(_ cancellation: @escaping @Sendable () -> Void) { lock.withLock { whileWaiting = cancellation } }

    /// False when it was cancelled before.
    func starts() -> Bool {
        lock.withLock {
            whileWaiting = nil
            return !cancelled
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

/// A read that goes on once something else is known. Its completion runs exactly once.
private final class WaitingPlaybackLoadOperation: DulcetPlaybackResourceLoadOperation, @unchecked Sendable {
    typealias Work = @Sendable (@escaping PlaybackLoadCompletion) -> (any DulcetPlaybackResourceLoadOperation)?
    private let lock = NSLock()
    private var completion: PlaybackLoadCompletion?
    private var work: Work?
    private var inner: (any DulcetPlaybackResourceLoadOperation)?
    private var cancelled = false

    init(_ completion: @escaping PlaybackLoadCompletion, work: @escaping Work) {
        self.completion = completion
        self.work = work
    }

    /// Only the first call does anything.
    func proceed() {
        guard let work = lock.withLock({ () -> Work? in
            defer { work = nil }
            return work
        }) else { return }
        guard let operation = work({ [weak self] in self?.end($0, $1) }) else { end(.cancelled, nil); return }
        let stop = lock.withLock {
            inner = operation
            return cancelled
        }
        if stop { operation.cancel() }
    }

    private func end(_ outcome: DulcetPlaybackResourceLoadOutcome, _ source: PlaybackSource?) {
        let completion = lock.withLock {
            defer { self.completion = nil }
            return self.completion
        }
        completion?(outcome, source)
    }

    func cancel() {
        let operation = lock.withLock {
            cancelled = true
            work = nil
            return inner
        }
        operation?.cancel()
        end(.cancelled, nil)
    }
}

/// One logical read that may be asked of the network more than once
/// (``DulcetPlaybackTransportRetryPolicy``). Its completion runs exactly once: with the read's
/// own outcome, or `.cancelled` when cancelled while waiting to ask again.
private final class RetryingPlaybackLoadOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    private let lock = NSLock()
    private var completion: PlaybackLoadCompletion?
    private var onFinish: (@Sendable () -> Void)?
    private var inner: (any DulcetPlaybackResourceLoadOperation)?
    private var pending: DispatchWorkItem?
    private var retryWork: (@Sendable () -> Void)?
    private var restartWork: (@Sendable () -> Void)?
    private var cancelled = false
    private var losses = 0
    private var attemptGeneration: UInt64 = 0
    private var receivedProgress = false
    /// Monotonic: the budget is a duration, never a wall-clock difference.
    private var firstLoss: TimeInterval?
    private var paused = false
    private var busyDeadline: DispatchTime?

    init(
        onFinish: @escaping @Sendable () -> Void,
        completion: @escaping PlaybackLoadCompletion
    ) {
        self.onFinish = onFinish
        self.completion = completion
    }

    func beginAttempt(restart: @escaping @Sendable () -> Void) -> (generation: UInt64, isRetry: Bool)? {
        lock.lock()
        defer { lock.unlock() }
        guard !cancelled, completion != nil else { return nil }
        attemptGeneration &+= 1
        receivedProgress = false
        restartWork = restart
        return (attemptGeneration, losses > 0)
    }

    func isCurrent(generation: UInt64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return !cancelled && attemptGeneration == generation
    }

    func noteProgress(generation: UInt64) {
        lock.lock()
        if attemptGeneration == generation { receivedProgress = true }
        lock.unlock()
    }

    func install(_ operation: any DulcetPlaybackResourceLoadOperation, generation: UInt64) {
        lock.lock()
        let shouldCancel = cancelled || completion == nil || attemptGeneration != generation
        if !shouldCancel { inner = operation }
        lock.unlock()
        if shouldCancel { operation.cancel() }
    }

    enum RetryDecision {
        case retry(TimeInterval)
        case budgetExhausted
        case superseded
    }

    /// Counts one more loss and answers whether to retry after a delay, give up because the
    /// policy's budget is spent, or ignore a cancelled/superseded attempt.
    func nextDelay(_ policy: DulcetPlaybackTransportRetryPolicy, generation: UInt64) -> RetryDecision {
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        defer { lock.unlock() }
        guard !cancelled, completion != nil, attemptGeneration == generation else { return .superseded }
        losses += 1
        let first = firstLoss ?? now
        firstLoss = first
        if let delay = policy.delay(afterFailures: losses, elapsed: now - first) {
            return .retry(delay)
        }
        return .budgetExhausted
    }

    // A paused player retains its loading request but no polling timer.
    // Only Play can restart it, and never before the original deadline.
    func setPlaybackPaused(_ value: Bool) {
        lock.withLock {
            paused = value
            if let busyDeadline {
                pending?.cancel()
                pending = nil
                if !paused, let restartWork {
                    scheduleLocked(deadline: busyDeadline, generation: attemptGeneration, restartWork)
                }
            }
        }
    }

    func waitForCapacity(after requested: TimeInterval, budget: TimeInterval, generation: UInt64) {
        let delay = min(10, requested)
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        guard !cancelled, completion != nil, attemptGeneration == generation,
              let restartWork else { lock.unlock(); return }
        let first = firstLoss ?? now
        firstLoss = first
        guard now - first + delay <= budget else {
            lock.unlock()
            completeAttempt(.failed(error: .serverBusy(retryAfter: delay), refreshReason: nil), generation: generation)
            return
        }
        inner = nil
        let deadline = DispatchTime.now() + delay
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
            retryWork = work
            scheduleLocked(deadline: .now() + delay, generation: generation, work)
            return true
        }
    }

    private func scheduleLocked(deadline: DispatchTime, generation: UInt64, _ work: @escaping @Sendable () -> Void) {
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.lock.lock()
            let proceeds = !self.cancelled && self.pending != nil && self.attemptGeneration == generation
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
        if let pending, let work = retryWork {
            self.pending = nil
            self.retryWork = nil
            self.attemptGeneration &+= 1
            lock.unlock()
            pending.cancel()
            DispatchQueue.global(qos: .userInitiated).async(execute: work)
            return
        }
        if cancelInFlight, busyDeadline == nil, let oldInner = inner, let work = restartWork, losses > 0 || !receivedProgress {
            self.inner = nil
            self.attemptGeneration &+= 1
            lock.unlock()
            oldInner.cancel()
            DispatchQueue.global(qos: .userInitiated).async(execute: work)
            return
        }
        lock.unlock()
    }

    func completeAttempt(_ outcome: DulcetPlaybackResourceLoadOutcome, source: PlaybackSource? = nil, generation: UInt64) {
        finish(outcome, source: source, of: generation)
    }

    func finish(_ outcome: DulcetPlaybackResourceLoadOutcome, source: PlaybackSource? = nil, of generation: UInt64? = nil) {
        lock.lock()
        if let generation, generation != attemptGeneration { lock.unlock(); return }
        let completion = completion
        let onFinish = onFinish
        self.completion = nil
        self.onFinish = nil
        self.retryWork = nil
        self.restartWork = nil
        self.inner = nil
        let pending = self.pending
        self.pending = nil
        lock.unlock()
        pending?.cancel()
        onFinish?()
        completion?(outcome, source)
    }

    func cancel() {
        lock.lock()
        cancelled = true
        attemptGeneration &+= 1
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
/// Where bytes came from: the authority of the one attempt that read them, and the file they are of.
private struct PlaybackSource: Sendable {
    let admitted: PlaybackAuthority
    /// The same without the resource that read them, for bytes that outlive it.
    let route: PlaybackAuthority
    var version: DulcetPlaybackFileVersion?
}
/// How a read ended, and with bytes their source.
private typealias PlaybackLoadCompletion = @Sendable (DulcetPlaybackResourceLoadOutcome, PlaybackSource?) -> Void
/// The head of an answer, before its bytes.
private typealias PlaybackHead = @Sendable (HTTPURLResponse, @escaping PlaybackAuthority) -> Void

/// The opening range of an original file, read once. AVFoundation asks for two bytes and then again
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

/// One version of a file: the server's strong entity tag, and the length.
struct DulcetPlaybackFileVersion: Equatable, Sendable {
    let tag: String
    let length: Int64
}

/// What an earlier attempt read of one version of a file (spec §12.8). Another attempt may use it only
/// once the server has shown that the file is still this one.
public struct DulcetPlaybackKeptBytes: Sendable {
    struct Piece: Sendable {
        let start: Int64
        let data: Data
        /// Whether the route it was read over is still admitted.
        let admitted: @Sendable () -> Bool
        var end: Int64 { start + Int64(data.count) }
    }
    let version: DulcetPlaybackFileVersion
    let information: DulcetPlaybackContentInformation
    /// In order, and none overlaps another.
    private(set) var pieces: [Piece] = []

    init(version: DulcetPlaybackFileVersion, information: DulcetPlaybackContentInformation) {
        self.version = version
        self.information = information
    }

    var count: Int { pieces.reduce(0) { $0 + $1.data.count } }

    /// Where the longest stretch without a hole ends: how far the song itself was read.
    var end: Int64 {
        var longest: (length: Int64, end: Int64) = (0, 0), start: Int64 = 0, end: Int64 = -1
        for piece in pieces {
            if piece.start != end { start = piece.start }
            end = piece.end
            if end - start > longest.length { longest = (end - start, end) }
        }
        return longest.end
    }

    func holds(_ offset: Int64) -> Bool { pieces.contains { $0.start <= offset && offset < $0.end } }

    /// The range that is needed next anyway. Of a file that is here to its end, the last byte.
    func proofRange(from offset: Int64) -> DulcetPlaybackByteRange {
        let start = min(end, version.length - 1)
        return gap(in: .init(start: start, endInclusive: min(start + DulcetPlaybackPieces.first, version.length) - 1))
    }

    /// As much of `range` as is missing in front of the next piece.
    func gap(in range: DulcetPlaybackByteRange) -> DulcetPlaybackByteRange {
        guard let next = pieces.first(where: { $0.start > range.start }) else { return range }
        return .init(start: range.start, endInclusive: min(range.endInclusive, next.start - 1))
    }

    /// Only what isn't here yet is added.
    func adding(_ data: Data, from start: Int64, admitted: @escaping @Sendable () -> Bool) -> DulcetPlaybackKeptBytes {
        var at = start, missing: [Piece] = []
        let end = start + Int64(data.count)
        func add(upTo limit: Int64) {
            guard at < limit else { return }
            let part = data.dropFirst(Int(at - start)).prefix(Int(limit - at))
            missing.append(Piece(start: at, data: part.count == data.count ? data : Data(part), admitted: admitted))
        }
        for piece in pieces where piece.end > at && piece.start < end {
            add(upTo: piece.start)
            at = max(at, piece.end)
        }
        add(upTo: end)
        var result = self
        result.pieces = (pieces + missing).sorted { $0.start < $1.start }
        return result
    }

    /// The bytes from the start of `range` on, no further than its end; nil when there are none.
    func read(_ range: DulcetPlaybackByteRange) -> (outcome: DulcetPlaybackResourceLoadOutcome, admitted: @Sendable () -> Bool)? {
        var used: [Piece] = [], data = Data(), at = range.start
        for piece in pieces where piece.start <= at && at < piece.end && at <= range.endInclusive {
            data.append(piece.data.dropFirst(Int(at - piece.start)).prefix(Int(range.endInclusive + 1 - at)))
            used.append(piece)
            at = piece.end
        }
        guard !used.isEmpty else { return nil }
        return (.loaded(data: data, contentInformation: information), { [used] in used.allSatisfy { $0.admitted() } })
    }
}

/// Where the preparation of the next song leaves what it reads, for the attempt that starts the song by
/// hand: that one is a session of its own and would otherwise read the same bytes again. Only ranges
/// the validator accepted get here, and only from a server that names the file's version.
public final class DulcetPlaybackHeldBytes: @unchecked Sendable {
    private static let limit = 4 * 1024 * 1024
    private let lock = NSLock()
    private var bytes: DulcetPlaybackKeptBytes?
    private var isClosed = false
    private let memoryPressure: any DispatchSourceMemoryPressure

    public init() {
        memoryPressure = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: .global())
        memoryPressure.setEventHandler { [weak self] in self?.drop() }
        memoryPressure.resume()
    }
    deinit { memoryPressure.cancel() }

    func keep(_ data: Data, from start: Int64, of version: DulcetPlaybackFileVersion,
              _ information: DulcetPlaybackContentInformation, admitted: @escaping @Sendable () -> Bool) {
        guard !data.isEmpty else { return }
        lock.withLock {
            guard !isClosed else { return }
            let known = bytes.flatMap { $0.version == version && $0.information == information ? $0 : nil }
                ?? DulcetPlaybackKeptBytes(version: version, information: information)
            let now = known.adding(data, from: start, admitted: admitted)
            bytes = now.count <= Self.limit ? now : known
        }
    }

    func keep(_ kept: DulcetPlaybackKeptBytes) {
        for piece in kept.pieces {
            keep(piece.data, from: piece.start, of: kept.version, kept.information, admitted: piece.admitted)
        }
    }

    /// Hands everything over for good. Whoever still reads for this preparation adds nothing more.
    public func take() -> DulcetPlaybackKeptBytes? {
        lock.withLock {
            isClosed = true
            defer { bytes = nil }
            return bytes
        }
    }

    private func drop() { lock.withLock { bytes = nil } }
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
    func append(_ data: Data, response: URLResponse?) {
        queue.async {
            guard self.terminal == nil, !self.retired else { return }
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
        queue.sync { body }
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

/// What the last range showed of the link: every range opens a connection of its own, and then the
/// bytes come.
struct DulcetPlaybackLink: Equatable, Sendable {
    let wait: TimeInterval
    let secondsPerByte: TimeInterval
    func seconds(for bytes: Int64) -> TimeInterval { wait + Double(bytes) * secondsPerByte }
}

/// How much one read of a song asks for (spec §12.5). A piece reaches the player only once all of it
/// is here, so the first piece at a new place is small and is soon heard on a slow link. Every piece
/// costs a connection of its own, so the pieces after it grow where that keeps nobody waiting, and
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

    /// The first piece at a new place: four seconds of music, or the next one comes too late on a slow
    /// link. That is more than ``first`` only above 262 kbit/s.
    static func first(bytesPerSecond: Double) -> Int64 {
        min(max(first, Int64(4 * bytesPerSecond / 65_536) * 65_536 + 65_536), 2 * first)
    }

    /// The smallest piece that lasts as long as fetching it takes; smaller ones leave the song a little
    /// further behind each time. Where none does, a middle one: gaps can't be avoided, only spread.
    static func least(bytesPerSecond: Double, link: DulcetPlaybackLink) -> Int64 {
        guard let carries = sizes.first(where: { Double($0) / bytesPerSecond >= link.seconds(for: $0) }) else { return 2 * first }
        return min(carries, 4 * first)
    }

    /// The piece after one of `length` bytes.
    /// - Parameters:
    ///   - bytesPerSecond: how fast the song is played; nil for one that is only being prepared, or
    ///     whose duration isn't known yet.
    ///   - lead: seconds until the listener has heard everything handed over; 0 before the music is on.
    static func next(after length: Int64, link: DulcetPlaybackLink?, bytesPerSecond: Double?, lead: TimeInterval,
                     fromTheTop: Bool) -> Int64 {
        guard let link else { return first }
        // The song's own data can start behind a large cover: a quick link fetches that in one go.
        let most = fromTheTop ? largest : min(largest, length * 2)
        let bearable = max(quick, lead - reserve)
        let grown = sizes.last { $0 <= most && link.seconds(for: $0) <= bearable } ?? first
        return max(grown, bytesPerSecond.map { least(bytesPerSecond: $0, link: link) } ?? first)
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
    private let now: @Sendable () -> ContinuousClock.Instant

    init(now: @escaping @Sendable () -> ContinuousClock.Instant = { .now }) { self.now = now }

    func note(_ timing: DulcetPlaybackTransferTiming) {
        guard timing.bytes >= Self.least, timing.wait >= 0, timing.total >= timing.wait else { return }
        let link = DulcetPlaybackLink(wait: timing.wait, secondsPerByte: (timing.total - timing.wait) / Double(timing.bytes))
        let instant = now()
        lock.withLock { last = (link, instant) }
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
    /// How long the song is, once it is the one to be heard.
    private var audibleDuration: TimeInterval?
    private var played: TimeInterval = 0
    private var rate = 1.0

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

    /// The song is the one to be heard, and this long. Never said of a song only being prepared.
    func noteAudible(duration: TimeInterval) {
        guard duration.isFinite, duration > 0 else { return }
        lock.withLock { audibleDuration = duration }
    }

    /// So much more of it was heard. A stall adds nothing, and neither does the way to a new place.
    func notePlayed(_ seconds: TimeInterval, rate: Double) {
        guard seconds > 0, rate > 0 else { return }
        lock.withLock {
            played += seconds
            self.rate = rate
        }
    }

    /// The audible song comes first (spec §12.8): while it waits for bytes, the song prepared behind it
    /// starts no further transfer. The one under way is left to finish, and nothing is thrown away.
    func setHeld(_ held: Bool) { resource.holdTransfers(held) }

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
        let pending = lock.withLock {
            defer { contexts.removeAll() }
            return Array(contexts.values)
        }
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
        guard !context.isCancelled else { return }
        if sizesPieces { size(context) }
        guard let range = Self.nextRange(
            offset: context.nextOffset,
            requestedEndExclusive: context.requestedEndExclusive,
            requestsToEnd: context.requestsToEnd,
            requiresAudioSignature: context.requiresAudioSignature,
            contentLength: context.contentInformation?.contentLength,
            pieceLength: context.pieceLength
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
                let responseData = data.prefix(responseLength)
                context.loadingRequest.dataRequest?.respond(with: responseData)
                self.traceHandler?(.responded(
                    requestID: context.requestID,
                    byteCount: responseData.count
                ))
                context.nextOffset += Int64(responseData.count)
                context.requiresAudioSignature = false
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
                if count > 0 {
                    context.loadingRequest.dataRequest?.respond(with: data.prefix(count))
                    context.nextOffset += Int64(count)
                    context.requiresAudioSignature = false
                    self.traceHandler?(.responded(requestID: context.requestID, byteCount: count))
                }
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
        let (duration, information, played, rate, readsNetwork) = lock.withLock {
            (audibleDuration, contentInformation, self.played, self.rate, self.readsNetwork)
        }
        guard readsNetwork else {
            context.pieceLength = context.requiresAudioSignature ? Self.initialChunkLength : DulcetPlaybackPieces.largest
            return
        }
        let bytesPerSecond = duration.flatMap { duration in
            information.flatMap { $0.contentLength > 0 ? Double($0.contentLength) / duration : nil }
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
        // Counted from the first piece asked for with the music on. What was handed over before that can
        // be a cover, and at a new place the player still has to get there.
        if context.heard == nil {
            if context.playedBefore.map({ played > $0 }) == true { context.heard = (context.nextOffset, played) }
            context.playedBefore = context.playedBefore ?? played
        }
        var lead: TimeInterval = 0
        if let bytesPerSecond, let heard = context.heard {
            lead = (Double(context.nextOffset - heard.offset) / bytesPerSecond - (played - heard.played)) / rate
        }
        context.pieceLength = DulcetPlaybackPieces.next(after: context.pieceLength, link: pace.link,
            bytesPerSecond: bytesPerSecond.map { $0 * rate }, lead: lead, fromTheTop: context.startOffset == 0)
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
        let context = contexts.removeValue(forKey: ObjectIdentifier(request))
        return context
    }
}

private final class LoadingContext: @unchecked Sendable {
    let loadingRequest: AVAssetResourceLoadingRequest
    let requestID: Int
    let requestedEndExclusive: Int64
    let requestsToEnd: Bool
    let startOffset: Int64
    var nextOffset: Int64
    var requiresAudioSignature: Bool
    /// Written on one read of this request at a time, like `nextOffset`.
    var pieceLength = DulcetPlaybackPieces.largest
    /// How much of the song had been heard at its second piece, and at the first one after more was.
    var playedBefore: TimeInterval?
    var heard: (offset: Int64, played: TimeInterval)?
    var contentInformation: DulcetPlaybackContentInformation?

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
        default:
            return .transport
        }
    }
}
