import DulcetCore
import DulcetKit
import Foundation
import Network

/// A configured client may outlive a credential refresh while its validated media is retained.
/// Only the controller and its playback resources own this lifetime; callback collaborators do not.
final class DulcetCorePlaybackWireLifetime: @unchecked Sendable {
    let client: ApplePlaybackWireClient
    private let lock = NSLock()
    private var closed = false
    private let closesClient: Bool

    init(client: ApplePlaybackWireClient, closesClient: Bool = true) {
        self.client = client
        self.closesClient = closesClient
    }

    func close() {
        lock.lock()
        guard !closed else { lock.unlock(); return }
        closed = true
        lock.unlock()
        client.close()
    }

    deinit { if closesClient { close() } }
}

/// Shared only by one canonical media binding. Each new open captures a client once; replacing
/// credentials never redirects an already authorized request or an old binding to a different user.
final class DulcetCorePlaybackWireSource: @unchecked Sendable {
    private let lock = NSLock()
    private var current: DulcetCorePlaybackWireLifetime?
    private var revoked = false
    private var binding: PlaybackEndpointAccount?
    private let identityAccess: AppleServerIdentityAccess?

    /// Standalone factory callers retain one immutable client and cannot rotate its account.
    init(client: ApplePlaybackWireClient) {
        identityAccess = nil
        binding = nil
        current = DulcetCorePlaybackWireLifetime(client: client, closesClient: false)
    }

    init(account: PlaybackEndpointAccount, identityAccess: AppleServerIdentityAccess? = nil) {
        self.identityAccess = identityAccess
        binding = account
        current = DulcetCorePlaybackWireLifetime(client: ApplePlaybackWireClient(account: account))
    }

    func select() -> DulcetCorePlaybackWireLifetime? {
        lock.lock()
        defer { lock.unlock() }
        return revoked || identityAccess?.authorized == false ? nil : current
    }

    @discardableResult
    func replace(account: PlaybackEndpointAccount) -> Bool {
        lock.lock()
        let binding = binding
        lock.unlock()
        guard let binding, MediaBindingIdentity.shared.sameAccount(first: binding, second: account) else {
            revoke()
            return false
        }
        let replacement = DulcetCorePlaybackWireLifetime(client: ApplePlaybackWireClient(account: account))
        lock.lock()
        guard !revoked, identityAccess?.authorized != false, self.binding === binding else { lock.unlock(); return false }
        let previous = current
        current = replacement
        lock.unlock()
        // Release outside the lock: close can complete a cancelled request synchronously.
        withExtendedLifetime(previous) {}
        return true
    }

    /// Authentication has already committed an alias in this binding's durable epoch.
    /// Existing opens keep their selected client; subsequent opens use the confirmed spelling.
    func adoptAuthenticatedAccount(previous: PlaybackEndpointAccount, confirmed: PlaybackEndpointAccount) -> Bool {
        let identity = MediaBindingIdentity.shared
        guard identity.isValidAccount(account: confirmed),
            previous.providerInstanceId == confirmed.providerInstanceId,
            identity.canonicalServerUrl(normalizedBaseUrl: previous.normalizedBaseUrl) ==
                identity.canonicalServerUrl(normalizedBaseUrl: confirmed.normalizedBaseUrl)
        else { return false }
        lock.lock()
        guard !revoked, let binding, identity.sameAccount(first: binding, second: previous) else {
            lock.unlock()
            return false
        }
        self.binding = confirmed
        lock.unlock()
        return replace(account: confirmed)
    }

    func revoke() {
        lock.lock()
        revoked = true
        let previous = current
        current = nil
        lock.unlock()
        withExtendedLifetime(previous) {}
    }
}

/// Per-attempt observations. Never keep the transport alive after the player releases it.
@MainActor
final class DulcetQualityRead {
    /// A version read ahead gets the one it is played under.
    var attempt: String
    let track: DulcetTrack
    let quality: StreamingQuality
    let delivery = DulcetPlaybackDelivery()
    var hasRanges: Bool { delivery.information?.supportsByteRanges == true }
    var committed = false
    /// Of a light version, when its beginning is to come in one lot.
    var openingLength: Int64?
    private var openingWindows = 0.0
    private var openingTime = 0.0
    var sample: (@Sendable (Double, Int64) -> Void)?

    init(attempt: String, track: DulcetTrack, quality: StreamingQuality) {
        self.attempt = attempt
        self.track = track
        self.quality = quality
    }

    /// The link as the whole opening has seen it. A single window can be data the system had held
    /// back and then delivered at once, which says nothing about the link.
    func openingSpeed(adding kbps: Double) -> Double {
        openingWindows += 1
        openingTime += 1 / kbps
        return openingWindows / openingTime
    }

    /// A pause or a new network path: what came before says nothing about the link now.
    func forgetOpening() {
        openingWindows = 0
        openingTime = 0
    }
}

/// Copies the exported Kotlin plan classes into DulcetKit value types at the Objective-C boundary.
enum DulcetCorePlaybackPlanFactory {
    @MainActor static func makePlan(
        client: ApplePlaybackWireClient,
        corePlan: AppleRemotePlaybackPlanDto,
        metadata: DulcetNowPlayingMetadata,
        duration: TimeInterval? = nil,
        retaining source: DulcetCorePlaybackWireSource? = nil,
        fixtureRequestOrigin: String? = nil,
        qualityRead: DulcetQualityRead? = nil,
        prefetch: Bool = false,
        onResource: (DulcetURLSessionPlaybackResource) -> Void = { _ in },
        wrapResource: (@MainActor (any DulcetPlaybackResourceLoading, DulcetAudioContainer) -> any DulcetPlaybackResourceLoading)? = nil
    ) -> DulcetPlaybackPlan {
        let deliveryProtocol: DulcetPlaybackDeliveryProtocol = switch corePlan.deliveryProtocol {
        case "HttpProgressive": .httpProgressive
        case "Hls": .hls
        default: .hls
        }
        let expectedContainer: DulcetAudioContainer = switch corePlan.expectedContainer {
        case "Mp3": .mp3
        case "Mp4": .mp4
        case "Wav": .wav
        case "Flac": .flac
        case "Ogg": .ogg
        case "AdtsAac": .adtsAAC
        default: .mp3
        }
        let resource = DulcetCorePlaybackResource(
            client: client,
            plan: corePlan,
            expectedContainer: expectedContainer,
            source: source ?? DulcetCorePlaybackWireSource(client: client),
            fixtureRequestOrigin: fixtureRequestOrigin,
            automaticMP3: qualityRead.map { $0.quality != .original } == true && corePlan.isTranscoded,
            openingLength: qualityRead?.openingLength,
            prefetch: prefetch,
            sample: qualityRead?.sample,
            delivery: qualityRead?.delivery
        )
        onResource(resource.sessionResource)
        var plan = DulcetPlaybackPlan(
            playbackSessionID: DulcetPlaybackSessionID(corePlan.playbackSessionId),
            attemptID: DulcetPlaybackAttemptID(corePlan.attemptId),
            deliveryProtocol: deliveryProtocol,
            expectedContainer: expectedContainer,
            resource: wrapResource?(resource, expectedContainer) ?? resource,
            metadata: metadata
        )
        plan.mediaTimeOffset = Double(corePlan.mediaTimeOffsetMilliseconds) / 1_000
        plan.duration = duration
        return plan
    }
}

private final class DulcetCorePlaybackResource: DulcetProgressivePlaybackResourceLoading,
    @unchecked Sendable {
    private let source: DulcetCorePlaybackWireSource
    let sessionResource: DulcetURLSessionPlaybackResource

    init(
        client: ApplePlaybackWireClient,
        plan: AppleRemotePlaybackPlanDto,
        expectedContainer: DulcetAudioContainer,
        source: DulcetCorePlaybackWireSource,
        fixtureRequestOrigin: String?,
        automaticMP3: Bool,
        openingLength: Int64?,
        prefetch: Bool,
        sample: (@Sendable (Double, Int64) -> Void)?,
        delivery: DulcetPlaybackDelivery?
    ) {
        self.source = source
        // The collaborators never retain this resource: otherwise resource -> session ->
        // authorizer/validator would keep both the resource and its client lifetime alive.
        let context = DulcetCorePlaybackRequestContext(source: source, plan: plan, fixtureRequestOrigin: fixtureRequestOrigin)
        sessionResource = DulcetURLSessionPlaybackResource(
            expectedContainer: expectedContainer,
            authorizer: context,
            validator: context,
            redirectEvaluator: context,
            streamsWholeResponses: plan.isTranscoded,
            automaticMP3: automaticMP3,
            openingLength: openingLength ?? 32 * 1024,
            isPrefetch: prefetch,
            throughputSample: sample,
            delivery: delivery,
            // A short network loss mid-song is ridden out from the buffer (spec §12.9).
            transportRetry: .playback
        )
    }

    var description: String { "DulcetCorePlaybackResource(<redacted>)" }

    func load(_ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        sessionResource.load(request, completion: completion)
    }

    var receivedPlaybackBytes: UInt64 { sessionResource.receivedPlaybackBytes }
    var waitingForServerCapacity: Bool { sessionResource.waitingForServerCapacity }
    func beginPlaybackSeek() { sessionResource.beginPlaybackSeek() }
    func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool {
        sessionResource.observeTransfers(observer)
    }
    func holdTransfers(_ held: Bool, interrupting: Bool) {
        sessionResource.holdTransfers(held, interrupting: interrupting)
    }

    func wakeTransportRetries(topologyChanged: Bool) {
        sessionResource.wakeTransportRetries(topologyChanged: topologyChanged)
    }

    var loadsWholeRepresentationProgressively: Bool { sessionResource.loadsWholeRepresentationProgressively }

    func setWholeRepresentationObserver(
        _ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    ) {
        sessionResource.setWholeRepresentationObserver(observer)
    }

    func loadProgressively(_ request: DulcetPlaybackResourceLoadRequest,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        sessionResource.loadProgressively(request, receive: receive, completion: completion)
    }
}

private final class DulcetCorePlaybackRequestContext: DulcetPlaybackRequestAuthorizing,
    DulcetPlaybackResponsePrefixValidating, DulcetPlaybackScopedRedirectEvaluating, DulcetPlaybackRouteFailureReporting, @unchecked Sendable {
    private weak var source: DulcetCorePlaybackWireSource?
    private let plan: AppleRemotePlaybackPlanDto
    private let fixtureRequestOrigin: String?

    init(source: DulcetCorePlaybackWireSource, plan: AppleRemotePlaybackPlanDto, fixtureRequestOrigin: String?) {
        self.source = source
        self.plan = plan
        self.fixtureRequestOrigin = fixtureRequestOrigin
    }

    func authorize(
        range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (
            Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>
        ) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        guard let selected = source?.select() else {
            completion(.failure(.transport))
            return DulcetCoreRetiredPlaybackOperation()
        }
        let operation = selected.client.startPrepareRequest(
            plan: plan,
            rangeStart: range.start,
            rangeEndInclusive: range.endInclusive
        ) { [weak source, plan, fixtureRequestOrigin] outcome in
            // Authorization may complete after the lineage was rejected. An old selected
            // client cannot grant a new open merely because it survived cancellation.
            guard source?.select() != nil else {
                completion(.failure(.transport))
                return
            }
            guard let prepared = outcome.request,
                  selected.client.isPreparedRequestCurrent(routeBaseUrl: prepared.routeBaseUrl, routeGeneration: prepared.routeGeneration),
                  let url = URL(string: prepared.url) else {
                completion(.failure(Self.failure(for: outcome.errorKind)))
                return
            }
            var request = URLRequest(url: url)
            request.cachePolicy = .reloadIgnoringLocalCacheData
            if let fixtureRequestOrigin {
                request.setValue(fixtureRequestOrigin, forHTTPHeaderField: "X-Dulcet-Playback-Origin")
            }
            prepared.hostHeader.map {
                request.setValue($0, forHTTPHeaderField: "Host")
            }
            prepared.authorization.map {
                request.setValue($0, forHTTPHeaderField: "Authorization")
            }
            prepared.rangeHeader.map {
                request.setValue($0, forHTTPHeaderField: "Range")
            }
            completion(.success(DulcetPlaybackAuthorizedRequest(request: request, routeBaseURL: prepared.routeBaseUrl, routeGeneration: prepared.routeGeneration, routeAttemptGeneration: prepared.routeAttemptGeneration)))
        }
        return DulcetCorePlaybackOperation(operation: operation, lifetime: selected)
    }

    func validatePrefix(response: DulcetPlaybackHTTPResponse) -> DulcetPlaybackResponseValidation {
        guard let selected = source?.select(), let length = response.contentLength else {
            return .rejected(error: .transport, refreshReason: nil)
        }
        let outcome = selected.client.validateResponsePrefix(plan: plan, statusCode: Int32(response.statusCode),
            contentType: response.contentType, contentLength: length, body: response.body,
            acceptRanges: response.acceptRanges, contentRange: response.contentRange)
        guard outcome.accepted, outcome.contentLength > 0 else {
            return .rejected(error: Self.failure(for: outcome.errorKind), refreshReason: .validationFailed)
        }
        return .accepted(contentInformation: .init(contentLength: outcome.contentLength,
            supportsByteRanges: outcome.supportsByteRanges,
            container: outcome.container.flatMap(DulcetAudioContainer.init(coreName:))))
    }

    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        guard let selected = source?.select() else {
            return .rejected(error: .transport, refreshReason: nil)
        }
        let outcome = selected.client.validateResponse(
            plan: plan,
            statusCode: Int32(response.statusCode),
            contentType: response.contentType,
            contentLength: response.contentLength ?? -1,
            retryAfter: response.retryAfter,
            acceptRanges: response.acceptRanges,
            contentRange: response.contentRange,
            body: response.body,
            requestedRangeStart: requestedRange.start,
            requestedRangeEndInclusive: requestedRange.endInclusive,
            requiresAudioSignature: requiresAudioSignature
        )
        guard outcome.accepted, outcome.contentLength >= 0 else {
            return .rejected(
                error: Self.failure(
                    for: outcome.errorKind,
                    retryAfterMilliseconds: outcome.retryAfterMilliseconds
                ),
                refreshReason: Self.refreshReason(for: outcome.refreshReason)
            )
        }
        return .accepted(
            contentInformation: DulcetPlaybackContentInformation(
                contentLength: outcome.contentLength,
                supportsByteRanges: outcome.supportsByteRanges,
                container: outcome.container.flatMap(DulcetAudioContainer.init(coreName:))
            )
        )
    }

    func evaluate(
        sourceURL: URL,
        proposedURL: URL,
        redirectsAlreadyFollowed: Int
    ) -> DulcetPlaybackRedirectDecision {
        guard let selected = source?.select() else { return .reject(.transport) }
        let outcome = selected.client.evaluateRedirect(
            sourceUrl: sourceURL.absoluteString,
            proposedUrl: proposedURL.absoluteString,
            redirectsAlreadyFollowed: Int32(redirectsAlreadyFollowed)
        )
        switch outcome.kind {
        case "preserve":
            return .followPreservingRequest
        case "strip":
            return .followStrippingQueryItems(Set(outcome.queryItemNamesToStrip))
        default:
            return .reject(.transport)
        }
    }

    func reportTransportFailure(routeBaseURL: String, routeGeneration: Int64, routeAttemptGeneration: Int64,
        completion: @escaping @Sendable () -> Void) {
        guard let selected = source?.select() else { completion(); return }
        _ = selected.client.startReportRouteFailure(routeBaseUrl: routeBaseURL, routeGeneration: routeGeneration,
            routeAttemptGeneration: routeAttemptGeneration, completion: completion)
    }

    var waitsForAddress: Bool { source?.select()?.client.connectionsEnrolled == true }

    func isCurrent(routeBaseURL: String, routeGeneration: Int64) -> Bool {
        source?.select()?.client.isPreparedRequestCurrent(routeBaseUrl: routeBaseURL, routeGeneration: routeGeneration) == true
    }

    func evaluate(
        routeBaseURL: String,
        routeGeneration: Int64,
        sourceURL: URL,
        proposedURL: URL,
        redirectsAlreadyFollowed: Int
    ) -> DulcetPlaybackRedirectDecision {
        guard let selected = source?.select() else { return .reject(.transport) }
        let outcome = selected.client.evaluateScopedRedirect(
            routeBaseUrl: routeBaseURL, routeGeneration: routeGeneration, sourceUrl: sourceURL.absoluteString,
            proposedUrl: proposedURL.absoluteString,
            redirectsAlreadyFollowed: Int32(redirectsAlreadyFollowed))
        return outcome.kind == "preserve" ? .followPreservingRequest : .reject(.transport)
    }

    private static func failure(
        for kind: String?,
        retryAfterMilliseconds: Int64 = -1
    ) -> DulcetPlaybackFailure {
        DulcetPlaybackFailure(coreKind: kind, retryAfterMilliseconds: retryAfterMilliseconds)
    }

    private static func refreshReason(for value: String?) -> DulcetPlaybackSourceRefreshReason? {
        switch value {
        case "Unauthorized": .unauthorized
        case "Expired": .expired
        case "ValidationFailed": .validationFailed
        default: nil
        }
    }
}

private final class DulcetCorePlaybackOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    private let operation: any ApplePlaybackWireOperation
    private let lifetime: DulcetCorePlaybackWireLifetime

    init(operation: any ApplePlaybackWireOperation, lifetime: DulcetCorePlaybackWireLifetime) {
        self.operation = operation
        self.lifetime = lifetime
    }

    func cancel() {
        operation.cancel()
    }
}

private final class DulcetCoreRetiredPlaybackOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    func cancel() {}
}

/// The one translation between the core's failure spellings and ``DulcetPlaybackFailure``, both
/// ways. Spec §12.12 classifies a failure from the error alone, so every distinction it uses must
/// come back to the core exactly as the core sent it: `coreName` of a value built from a core kind
/// is that kind again for a Server code, the two item-content failures and an unsupported
/// capability. The connection-class kinds still share names, which is safe: they all stop.
extension DulcetPlaybackFailure {
    init(coreKind kind: String?, retryAfterMilliseconds: Int64 = -1) {
        let parts = kind?.split(separator: ":", omittingEmptySubsequences: false).map(String.init) ?? []
        switch (parts.first, parts.count) {
        case ("authentication", 1): self = .authentication
        case ("forbidden", 1): self = .forbidden
        case ("serverBusy", 1):
            self = .serverBusy(
                retryAfter: retryAfterMilliseconds >= 0
                    ? TimeInterval(retryAfterMilliseconds) / 1_000
                    : nil
            )
        case ("protocol", 1), ("security", 1), ("protocolViolation", 1): self = .protocolViolation
        case ("tlsUntrusted", 1): self = .tlsUntrusted
        case ("sourceUnavailable", 1): self = .sourceUnavailable
        case ("unsupportedPlan", 1): self = .unsupportedPlan
        case ("undecodable", 1): self = .undecodable
        case ("engine", 1): self = .engine
        case ("unexpectedBinary", 1): self = .unexpectedBinary
        case ("unexpectedContentType", 3): self = .unexpectedContentType(observed: parts[1], expected: parts[2])
        case ("serverKnown", 2) where Int(parts[1]) != nil: self = .server(code: Int(parts[1])!)
        case ("serverUnknown", 2) where Int(parts[1]) != nil: self = .unrecognizedServerError(code: Int(parts[1])!)
        case ("capabilityUnsupported", 2): self = .capabilityUnsupported(feature: parts[1])
        default: self = .transport
        }
    }

    /// The name `ApplePlaybackQueueClient.recordFailed*` accepts for this failure.
    var coreName: String {
        switch self {
        case .authentication: "authentication"
        case .forbidden: "forbidden"
        case .serverBusy: "serverBusy"
        case .protocolViolation: "protocolViolation"
        case .sourceUnavailable: "sourceUnavailable"
        case .unsupportedPlan: "unsupportedPlan"
        case .transport, .tlsUntrusted: "transport"
        case .engine: "engine"
        case .undecodable: "undecodable"
        case let .unexpectedContentType(observed, expected): "unexpectedContentType:\(observed):\(expected)"
        case .unexpectedBinary: "unexpectedBinary"
        case let .server(code): "serverKnown:\(code)"
        case let .unrecognizedServerError(code): "serverUnknown:\(code)"
        case let .capabilityUnsupported(feature): "capabilityUnsupported:\(feature)"
        }
    }
}

/// The device's streaming-quality setting (spec §12.5): the person's choice, saved in the core's
/// stored form, and the network's cost as `NWPathMonitor` reports it. The core's policy decides
/// which quality the next resolve uses; this only feeds it. A path the system calls expensive
/// (cellular, a personal hotspot) or constrained (Low Data Mode) is metered. Until the first
/// report the policy treats the network as metered.
@MainActor
final class DulcetCoreStreamingQuality: DulcetStreamingQualitySetting {
    static let defaultsKey = "dulcet.streamingQuality"

    private var chosePreference = false
    private let policy = StreamingQualityPolicy(
        preference: StreamingQualityPreference(unmetered: .automatic, metered: .automatic)
    )
    private let defaults: UserDefaults
    /// Sendable, so the nonisolated deinit may cancel it.
    private nonisolated let monitor: NWPathMonitor?
    private var previousRoute: DulcetRouteKey?
    private var lastUsableRoute: DulcetRouteKey?
    /// Called when the quality the next resolve would use has changed.
    var onQualityChange: (@MainActor () -> Void)?
    /// Another network, whatever it costs: what the one before carried says nothing any more.
    var onPathChange: (@MainActor () -> Void)?

    init(defaults: UserDefaults = .standard, monitorsNetwork: Bool = true) {
        self.defaults = defaults
        monitor = monitorsNetwork ? NWPathMonitor() : nil
        restorePreference()
        startMonitoring()
    }

    func restorePreference() {
        guard !chosePreference else { return }
        // A saved Original is explicit, including when only the other field was changed.
        if let stored = defaults.string(forKey: Self.defaultsKey) {
            if policy.restore(stored: stored) { onQualityChange?() }
        }
    }

    deinit {
        monitor?.cancel()
    }

    /// The quality the next resolve applies.
    var currentQuality: StreamingQuality { policy.currentQuality }

    var preference: DulcetStreamingQualityPreference {
        let stored = policy.preference
        return DulcetStreamingQualityPreference(
            unmetered: Self.presentation(stored.unmetered),
            metered: Self.presentation(stored.metered)
        )
    }

    func setPreference(_ preference: DulcetStreamingQualityPreference) {
        chosePreference = true
        let changed = policy.setPreference(preference: StreamingQualityPreference(
            unmetered: Self.core(preference.unmetered),
            metered: Self.core(preference.metered)
        ))
        defaults.set(policy.preference.encoded(), forKey: Self.defaultsKey)
        if changed { onQualityChange?() }
    }

    /// What the current network costs. A path with no usable route is not reported: the last
    /// classification stands until a usable path says otherwise.
    func setNetwork(_ network: NetworkCostClass) {
        if policy.setNetwork(network: network) { onQualityChange?() }
    }

    private func startMonitoring() {
        guard let monitor else { return }
        monitor.pathUpdateHandler = { [weak self] path in
            let route = DulcetRouteKey(path: path)
            Task { @MainActor in
                guard let self else { return }
                guard self.previousRoute != route else { return }
                let changed = self.previousRoute != nil
                self.previousRoute = route
                let qualityChanged = route.status == .satisfied && self.policy.setNetwork(
                    network: route.isExpensive || route.isConstrained ? .metered : .unmetered)
                if route.status == .satisfied {
                    if let last = self.lastUsableRoute, !route.isSameNetwork(as: last) { self.onPathChange?() }
                    self.lastUsableRoute = route
                }
                if qualityChanged { self.onQualityChange?() }
                if changed { ConnectionNetworkEvents.shared.topologyChanged() }
            }
        }
        monitor.start(queue: .main)
    }

    static func presentation(_ quality: StreamingQuality) -> DulcetStreamingQuality {
        DulcetStreamingQuality(rawValue: quality.wireName) ?? .original
    }

    static func core(_ quality: DulcetStreamingQuality) -> StreamingQuality {
        switch quality {
        case .automatic: .automatic
        case .original: .original
        case .kbps320: .kbps320
        case .kbps256: .kbps256
        case .kbps192: .kbps192
        case .kbps128: .kbps128
        case .kbps96: .kbps96
        }
    }
}

/// The device's download-quality setting (spec §12.5, §14.5): the person's choice for new
/// downloads, saved per device beside streaming quality. Original is the default; Automatic is
/// never offered or stored here.
@MainActor
final class DulcetCoreDownloadQuality: DulcetDownloadQualitySetting {
    static let defaultsKey = "dulcet.downloadQuality"

    private let defaults: UserDefaults
    private var choseQuality = false
    private(set) var quality: DulcetDownloadQuality = .original
    /// Called when the person changes the download quality.
    var onQualityChange: (@MainActor (DulcetDownloadQuality) -> Void)?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        restoreQuality()
    }

    func restoreQuality() {
        guard !choseQuality else { return }
        let decoded = DownloadQuality.Companion.shared.decode(stored: defaults.string(forKey: Self.defaultsKey))
        quality = Self.presentation(decoded)
    }

    var coreQuality: DownloadQuality { Self.core(quality) }

    func setQuality(_ quality: DulcetDownloadQuality) {
        choseQuality = true
        let changed = self.quality != quality
        self.quality = quality
        defaults.set(Self.core(quality).wireName, forKey: Self.defaultsKey)
        if changed { onQualityChange?(quality) }
    }

    static func presentation(_ quality: DownloadQuality) -> DulcetDownloadQuality {
        DulcetDownloadQuality(rawValue: quality.wireName) ?? .original
    }

    static func core(_ quality: DulcetDownloadQuality) -> DownloadQuality {
        switch quality {
        case .original: .original
        case .kbps320: .kbps320
        case .kbps256: .kbps256
        case .kbps192: .kbps192
        case .kbps128: .kbps128
        case .kbps96: .kbps96
        }
    }
}

/// The device's listening settings (spec §14.8 AutoPlay, §12.8 crossfade), saved on this device.
/// AutoPlay is on until the person turns it off; crossfade is off until they choose a length.
@MainActor
final class DulcetCoreListeningSettings: DulcetListeningSetting {
    static let autoplayKey = "dulcet.autoplay"
    static let crossfadeKey = "dulcet.crossfadeSeconds"
    static let djKey = "dulcet.dj"
    static let djAmountKey = "dulcet.dj.amount"

    private let defaults: UserDefaults
    /// Called after the person changes either setting.
    var onChange: (@MainActor () -> Void)?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    var listeningPreference: DulcetListeningPreference {
        DulcetListeningPreference(
            autoplayEnabled: defaults.object(forKey: Self.autoplayKey) as? Bool ?? true,
            crossfadeSeconds: Int(PlaybackCrossfade.shared.decodeSeconds(
                stored: (defaults.object(forKey: Self.crossfadeKey) as? Int).map { KotlinInt(int: Int32($0)) }
            )),
            dj: DulcetDJ(isOn: defaults.bool(forKey: Self.djKey),
                amount: defaults.object(forKey: Self.djAmountKey) as? Int ?? DulcetDJ.usualAmount)
        )
    }

    func setListeningPreference(_ preference: DulcetListeningPreference) {
        guard preference != listeningPreference else { return }
        defaults.set(preference.autoplayEnabled, forKey: Self.autoplayKey)
        defaults.set(preference.crossfadeSeconds, forKey: Self.crossfadeKey)
        defaults.set(preference.dj.isOn, forKey: Self.djKey)
        defaults.set(preference.dj.amount, forKey: Self.djAmountKey)
        onChange?()
    }
}

/// The device's Dolby Atmos setting (spec §29.4), saved on this device: Automatic until the person
/// chooses Always On or Off.
@MainActor
final class DulcetCoreDolbyAtmos: DulcetDolbyAtmosSetting {
    static let defaultsKey = "dulcet.dolbyAtmos"

    private let defaults: UserDefaults
    /// Called after the person changes it.
    var onChange: (@MainActor () -> Void)?
    /// The switch in Now Playing, which also changes the song that plays.
    var onSwitch: (@MainActor (Bool) -> Void)?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    func switchPlaying(on: Bool) { onSwitch?(on) }

    var mode: DulcetDolbyAtmosMode {
        DulcetDolbyAtmosMode(storedName: defaults.string(forKey: Self.defaultsKey))
    }

    func setMode(_ mode: DulcetDolbyAtmosMode) {
        guard mode != self.mode else { return }
        defaults.set(mode.rawValue, forKey: Self.defaultsKey)
        onChange?()
    }
}

/// A library track as the shells show it. Shared by the library browser and the playback
/// controller (AutoPlay's answers), which the playback integration tests compile without the
/// production composition.
enum DulcetCoreLibraryTrackCopy {
    static func track(
        _ track: AppleLibraryTrackDto,
        fallbackArtworkKey: String? = nil
    ) -> DulcetTrack {
        DulcetTrack(
            id: DulcetProviderItemID(
                providerInstanceID: track.providerInstanceId,
                rawID: track.rawId
            ),
            title: track.title,
            credits: track.credits.map(credit),
            albumTitle: track.albumTitle,
            discNumber: track.discNumber?.intValue,
            trackNumber: track.trackNumber?.intValue,
            duration: track.durationMilliseconds > 0 ? .milliseconds(track.durationMilliseconds) : nil,
            sourceContainer: track.sourceContainer.flatMap(DulcetAudioContainer.init(coreName:)),
            mediaSourceID: track.mediaSourceId,
            artwork: artwork(
                fallbackSeed: track.rawId,
                providerInstanceID: track.providerInstanceId,
                artworkKey: track.artworkKey ?? fallbackArtworkKey
            ),
            albumID: track.albumRawId.map {
                DulcetProviderItemID(providerInstanceID: track.providerInstanceId, rawID: $0)
            },
            hasAtmosMix: track.atmos,
            trackGainDb: track.trackGainDb?.doubleValue,
            trackPeak: track.trackPeak?.doubleValue,
            streamed: DulcetStreamedSong(service: track.service, isrc: track.isrc, mayPreload: track.mayPreload)
        )
    }

    static func credit(_ credit: AppleLibraryCreditDto) -> DulcetCredit {
        let role: DulcetCreditRole = credit.role == "AlbumArtist" ? .albumArtist : .artist
        let id: DulcetProviderItemID? = if let providerInstanceID = credit.providerInstanceId,
                    let rawID = credit.rawId {
            DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: rawID)
        } else {
            nil
        }
        return DulcetCredit(role: role, name: credit.name, id: id)
    }

    private static func artwork(
        fallbackSeed: String,
        providerInstanceID: String,
        artworkKey: String?
    ) -> DulcetArtwork {
        let palettes = DulcetArtworkPalette.allCases
        let index = fallbackSeed.unicodeScalars.reduce(0) {
            ($0 + Int($1.value)) % palettes.count
        }
        return DulcetArtwork(
            seed: fallbackSeed,
            palette: palettes[index],
            remoteReference: artworkKey.map {
                DulcetArtworkReference(serverID: providerInstanceID, artworkKey: $0)
            }
        )
    }
}
