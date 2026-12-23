import AVFoundation
import Foundation
import Network
import os
import Testing
@testable import DulcetKit

@Suite(.serialized)
struct PlaybackResourceLoadingTests {
@Test
func rangePolicyKeepsSignatureProbeSmallAndBoundsLaterReads() {
    func range(_ offset: Int64, _ end: Int64, signature: Bool = false,
               total: Int64? = nil, toEnd: Bool = false) -> DulcetPlaybackByteRange? {
        DulcetAVAssetResourceLoaderDelegate.nextRange(
            offset: offset, requestedEndExclusive: end, requestsToEnd: toEnd,
            requiresAudioSignature: signature, contentLength: total)
    }

    // AVFoundation can ask for just two header bytes; the validator still needs its probe.
    #expect(range(0, 2, signature: true) == .init(start: 0, endInclusive: 262_143))
    #expect(range(0, 10_485_760, signature: true) == .init(start: 0, endInclusive: 262_143))
    #expect(range(0, 2, signature: true, total: 100) == .init(start: 0, endInclusive: 99))
    // A later contiguous read and a seek both use at most 1 MiB.
    #expect(range(262_144, 10_485_760, total: 10_485_760) ==
        .init(start: 262_144, endInclusive: 1_310_719))
    #expect(range(7_340_032, 10_485_760, total: 10_485_760) ==
        .init(start: 7_340_032, endInclusive: 8_388_607))
    // The requested end wins even when the representation has more bytes.
    #expect(range(7_340_032, 7_340_132, total: 10_485_760) ==
        .init(start: 7_340_032, endInclusive: 7_340_131))
    // The known resource end wins even when the request extends past it.
    #expect(range(9_699_328, 20_000_000, total: 10_485_760) ==
        .init(start: 9_699_328, endInclusive: 10_485_759))
    // All-data-to-end requests use the discovered total after the initial probe.
    #expect(range(262_144, 2, total: 10_485_760, toEnd: true) ==
        .init(start: 262_144, endInclusive: 1_310_719))
    #expect(range(100, 100, total: 1_000) == nil)
    #expect(range(1_000, 2_000, total: 1_000) == nil)
}

@Test
func unusedResourcesReleaseWithoutConstructingADelegateDuringDeinitialization() async {
    for _ in 0..<20 {
        var resource: DulcetURLSessionPlaybackResource? = makeURLSessionResource(
            validator: AcceptingPlaybackValidator(), configuration: .ephemeral)
        weak var released = resource
        resource = nil
        #expect(released == nil)
    }
    // Invalidation is asynchronous; let an illegally resurrected delegate receive its callback.
    try? await Task.sleep(for: .milliseconds(100))
}

@Test
func completedResourceReleasesItsSessionAndDelegate() async {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { _ in
        .response(status: 206, headers: ["Content-Type": "audio/mpeg", "Content-Length": "3",
            "Content-Range": "bytes 0-2/3"], body: Data("ID3".utf8))
    }
    var resource: DulcetURLSessionPlaybackResource? = makeURLSessionResource(
        validator: AcceptingPlaybackValidator(), configuration: configuration)
    weak var released = resource
    let outcome = await load(resource!)
    guard case .loaded = outcome else { Issue.record("Positive HTTP fixture did not load"); return }
    resource = nil
    for _ in 0..<100 {
        if released == nil { break }
        try? await Task.sleep(for: .milliseconds(10))
    }
    #expect(released == nil, "A finished session's delegate must not retain its resource forever")
}

@Test
func releasingAnActiveResourceCancelsItsOutstandingLoadExactlyOnce() async {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    let capture = ResourceRetirementCapture()
    let holder = PlaybackOperationHolder()
    var resource: DulcetURLSessionPlaybackResource? = makeURLSessionResource(
        validator: AcceptingPlaybackValidator(), configuration: configuration)
    weak var released = resource
    await withCheckedContinuation { (started: CheckedContinuation<Void, Never>) in
        ScriptedPlaybackURLProtocol.install { _ in .held { started.resume() } }
        holder.operation = resource!.load(.init(range: .init(start: 0, endInclusive: 2),
            requiresAudioSignature: true)) { capture.record($0) }
    }
    resource = nil
    for _ in 0..<100 {
        if released == nil && capture.count > 0 { break }
        try? await Task.sleep(for: .milliseconds(10))
    }
    #expect(released == nil)
    #expect(capture.count == 1)
    #expect(capture.cancelled)
    holder.operation?.cancel()
    try? await Task.sleep(for: .milliseconds(20))
    #expect(capture.count == 1, "Late native cancellation must not complete a retired transfer twice")
}

@Test @MainActor
func releasingLoaderCancelsNativeRequestsAndIgnoresLateCompletion() async throws {
    let resource = SuspendedLoaderResource()
    let trace = LoaderRetirementTrace()
    let proxy = RetiringLoaderProxy(delegate: DulcetAVAssetResourceLoaderDelegate(
        resource: resource, attemptID: .init("loader-retirement"), expectedContainer: .wav,
        traceHandler: { trace.record($0) }, failureHandler: { _, _, _ in trace.recordFailure() }))
    weak var released = proxy.delegate
    let queue = DispatchQueue(label: "test.loader-retirement")
    let asset = AVURLAsset(url: URL(string: "dulcet-stream://retirement/track.wav")!)
    asset.resourceLoader.setDelegate(proxy, queue: queue)
    let player = AVPlayer(playerItem: AVPlayerItem(asset: asset))
    defer {
        player.pause()
        player.replaceCurrentItem(with: nil)
        asset.cancelLoading()
        asset.resourceLoader.setDelegate(nil, queue: nil)
    }
    player.play()
    for _ in 0..<500 {
        if resource.loadCount > 0 { break }
        try await Task.sleep(for: .milliseconds(10))
    }
    try #require(resource.loadCount > 0, "A real native resource request must reach the loader")
    // Keep the native asset, proxy and player installed. Only the real delegate loses its owner,
    // so an AVFoundation didCancel from item removal cannot rescue missing deinit cleanup.
    queue.sync { proxy.delegate = nil }
    #expect(released == nil)
    let started = trace.startedCount
    #expect(started > 0)
    #expect(resource.cancelCount == resource.loadCount)
    #expect(trace.cancelledCount == started)
    #expect(trace.terminalCount == started)
    resource.completeLate()
    resource.cancelAgain()
    try await Task.sleep(for: .milliseconds(30))
    #expect(resource.cancelCount == resource.loadCount)
    #expect(trace.cancelledCount == started)
    #expect(trace.terminalCount == started)
    #expect(trace.failureCount == 0)
}

@Test
func partialResponsePublishesContentRangeTotalRatherThanRangeLength() async throws {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { _ in
        .response(
            status: 206,
            headers: [
                "Content-Type": "audio/mpeg",
                "Content-Length": "3",
                "Content-Range": "bytes 0-2/7550103",
            ],
            body: Data("ID3".utf8)
        )
    }
    let validator = TotalLengthValidator(expected: 7_550_103)
    let resource = makeURLSessionResource(
        validator: validator,
        configuration: configuration
    )

    let outcome = await load(resource)

    guard case let .loaded(data, information) = outcome else {
        Issue.record("valid partial response did not load")
        return
    }
    #expect(data == Data("ID3".utf8))
    #expect(information == .init(contentLength: 7_550_103, supportsByteRanges: true))
    #expect(validator.observationCount == 1)
}

@Test
func partialResponseWithoutAResourceTotalFailsBeforeValidation() async throws {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { _ in
        .response(
            status: 206,
            headers: [
                "Content-Type": "audio/mpeg",
                "Content-Length": "3",
            ],
            body: Data("ID3".utf8)
        )
    }
    let validator = TotalLengthValidator(expected: 3)
    let resource = makeURLSessionResource(
        validator: validator,
        configuration: configuration
    )

    let outcome = await load(resource)

    guard case let .failed(error, refreshReason) = outcome else {
        Issue.record("partial response without a resource total did not fail closed")
        return
    }
    #expect(error == .protocolViolation)
    #expect(refreshReason == .validationFailed)
    #expect(validator.observationCount == 0)
}

@Test
func urlSessionPlaybackResourcePassesEveryNegativeHTTPShapeToTheCoreValidator() async throws {
    let cases: [(String, ScriptedPlaybackURLProtocol.Response, DulcetPlaybackFailure)] = [
        (
            "envelope delivered at HTTP 200",
            .response(
                status: 200,
                headers: ["Content-Type": "application/json"],
                body: Data(#"{"subsonic-response":{"status":"failed","error":{"code":40}}}"#.utf8)
            ),
            .authentication
        ),
        (
            "bare HTTP error with no envelope",
            .response(
                status: 503,
                headers: ["Content-Type": "text/plain"],
                body: Data("temporarily unavailable".utf8)
            ),
            .sourceUnavailable
        ),
        (
            "truncated successful audio body",
            .response(
                status: 200,
                headers: ["Content-Type": "audio/mpeg", "Content-Length": "2"],
                body: Data([0x49, 0x44])
            ),
            .protocolViolation
        ),
    ]

    for (label, response, expectedFailure) in cases {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
        ScriptedPlaybackURLProtocol.install { _ in response }
        let validator = NegativeShapeValidator(expectedLabel: label)
        let resource = makeURLSessionResource(
            validator: validator,
            configuration: configuration
        )

        let outcome = await load(resource)
        guard case let .failed(error, refreshReason) = outcome else {
            Issue.record("\(label) did not fail closed")
            continue
        }
        #expect(error == expectedFailure)
        #expect(refreshReason == (expectedFailure == .authentication ? .unauthorized : .validationFailed))
        #expect(validator.observationCount == 1)
    }
}

@Test
func aBodyEndedByALostConnectionReachesTheValidatorWithEveryByteReceived() async throws {
    // A body short of its declared length ends in -1005 after URLSession delivers what arrived
    // (OBSERVED on macOS against Navidrome 0.63.2: 24,576 declared, 24,012 delivered -- a prefix of
    // a 24,639-byte body, the estimate having undershot). The core validator decides what that is;
    // since no request asks for an estimate it treats every declared length as exact and refuses it
    // (spec §12.5). This pins only that the loader hands it every byte.
    let body = Data("ID3".utf8) + Data(repeating: 0xFF, count: 61)
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { _ in
        .endedByLostConnection(
            status: 200,
            headers: ["Content-Type": "audio/mpeg", "Content-Length": "96"],
            body: body
        )
    }
    let validator = ShortBodyValidator(verdict: .accepted(
        contentInformation: .init(contentLength: Int64(body.count), supportsByteRanges: false)
    ))
    let resource = makeURLSessionResource(validator: validator, configuration: configuration)

    let outcome = await load(resource, range: .init(start: 0, endInclusive: 262_143))

    guard case let .loaded(data, information) = outcome else {
        Issue.record("a body ended by a lost connection did not reach the validator: \(outcome)")
        return
    }
    #expect(data == body)
    #expect(information == .init(contentLength: Int64(body.count), supportsByteRanges: false))
    #expect(validator.observed.map(\.body) == [body])
    #expect(validator.observed.map(\.contentLength) == [96])
}

@Test
func aLostConnectionStaysATransportFailureWhenTheValidatorRefusesTheShortBody() async throws {
    // An exact length cut short is truncation; the validator refuses it, and the load reports the
    // lost connection it was, not the validator's verdict on a body that never completed.
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { _ in
        .endedByLostConnection(
            status: 200,
            headers: ["Content-Type": "audio/mpeg", "Content-Length": "96"],
            body: Data("ID3".utf8)
        )
    }
    let validator = ShortBodyValidator(verdict: .rejected(error: .protocolViolation, refreshReason: .validationFailed))
    let resource = makeURLSessionResource(validator: validator, configuration: configuration)

    let outcome = await load(resource, range: .init(start: 0, endInclusive: 262_143))

    guard case let .failed(error, refreshReason) = outcome else {
        Issue.record("a refused short body did not fail")
        return
    }
    #expect(error == .transport)
    #expect(refreshReason == nil)
    #expect(validator.observed.count == 1)
}

@Test
func aLostConnectionWithNoBodyNoDeclaredLengthOrAPartialAnswerFailsWithoutValidation() async throws {
    let cases: [(String, Int, [String: String], Data)] = [
        ("no body byte delivered", 200, ["Content-Type": "audio/mpeg", "Content-Length": "96"], Data()),
        // A chunked 200 declares no length, so a real drop could not be told from the end.
        ("a 200 that declared no length", 200, ["Content-Type": "audio/mpeg"], Data("ID3".utf8)),
        (
            "a partial answer cut short",
            206,
            ["Content-Type": "audio/mpeg", "Content-Length": "96", "Content-Range": "bytes 0-95/960"],
            Data("ID3".utf8)
        ),
    ]
    for (label, status, headers, body) in cases {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
        ScriptedPlaybackURLProtocol.install { _ in
            .endedByLostConnection(status: status, headers: headers, body: body)
        }
        let validator = ShortBodyValidator(verdict: .accepted(
            contentInformation: .init(contentLength: 3, supportsByteRanges: false)
        ))
        let resource = makeURLSessionResource(validator: validator, configuration: configuration)

        let outcome = await load(resource, range: .init(start: 0, endInclusive: 262_143))

        guard case let .failed(error, refreshReason) = outcome else {
            Issue.record("\(label) did not fail")
            continue
        }
        #expect(error == .transport, "\(label)")
        #expect(refreshReason == nil, "\(label)")
        #expect(validator.observed.isEmpty, "\(label)")
    }
}

@Test
func aCompleteChunkedAnswerToARangedReadReachesTheValidatorWithNoDeclaredLength() async throws {
    // What a cold Navidrome transcode answers once the request asks for no estimate (spec §12.5,
    // §28 2026-10-04): HTTP 200, no Content-Length, the Range ignored, every byte, and a clean end.
    // OBSERVED against Navidrome 0.63.2: 24,639 bytes for "Dulcet Health Probe" at 96 kbps.
    let body = Data("ID3".utf8) + Data(repeating: 0xFF, count: 24_639 - 3)
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { _ in
        .response(
            status: 200,
            headers: ["Content-Type": "audio/mpeg", "Accept-Ranges": "none"],
            body: body
        )
    }
    let validator = ShortBodyValidator(verdict: .accepted(
        contentInformation: .init(contentLength: Int64(body.count), supportsByteRanges: false)
    ))
    let resource = makeURLSessionResource(validator: validator, configuration: configuration)

    let outcome = await load(resource, range: .init(start: 0, endInclusive: 262_143))

    guard case let .loaded(data, information) = outcome else {
        Issue.record("a complete chunked answer did not load: \(outcome)")
        return
    }
    #expect(data == body)
    #expect(information == .init(contentLength: Int64(body.count), supportsByteRanges: false))
    #expect(validator.observed.map(\.body) == [body])
    #expect(validator.observed.map(\.contentLength) == [nil])
    #expect(validator.observed.map(\.statusCode) == [200])
}

@Test
func credentialBearingCrossOriginRedirectStripsCanariesBeforeTheTargetRequest() async throws {
    let usernameCanary = "redirect-user-canary"
    let tokenCanary = "redirect-token-canary"
    let saltCanary = "redirect-salt-canary"
    let source = URL(
        string: "https://source.invalid/stream?u=\(usernameCanary)&t=\(tokenCanary)&s=\(saltCanary)&v=1.16.1"
    )!
    let target = URL(
        string: "https://object-store.invalid/audio.mp3?u=\(usernameCanary)&t=\(tokenCanary)&s=\(saltCanary)&object-signature=keep-me"
    )!
    let observations = RedirectRequestObservations()
    ScriptedPlaybackURLProtocol.install { request in
        observations.append(request.url!)
        if request.url?.host == source.host {
            return .redirect(target)
        }
        return .response(
            status: 206,
            headers: [
                "Content-Type": "audio/mpeg",
                "Content-Length": "3",
                "Content-Range": "bytes 0-2/3",
                "Accept-Ranges": "bytes",
            ],
            body: Data("ID3".utf8)
        )
    }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    let resource = DulcetURLSessionPlaybackResource(
        expectedContainer: .mp3,
        authorizer: FixedPlaybackAuthorizer(url: source),
        validator: AcceptingPlaybackValidator(),
        redirectEvaluator: CredentialStrippingRedirectEvaluator(),
        sessionConfiguration: configuration
    )

    let outcome = await load(resource)
    guard case let .loaded(data, information) = outcome else {
        Issue.record("credential-stripped redirect did not reach the validated target response")
        return
    }
    #expect(data == Data("ID3".utf8))
    #expect(information == .init(contentLength: 3, supportsByteRanges: true))
    let targetURLs = observations.urls.filter { $0.host == target.host }
    #expect(targetURLs.count == 1)
    let renderedTargets = targetURLs.map(\.absoluteString)
    for canary in [usernameCanary, tokenCanary, saltCanary] {
        #expect(renderedTargets.allSatisfy { !$0.contains(canary) })
    }
    #expect(renderedTargets.allSatisfy { $0.contains("object-signature=keep-me") })
}
}

/// The requests a scripted server saw, in order, with the answer each was given.
private final class ScriptedRequestLog: @unchecked Sendable {
    private let lock = NSLock()
    private var ranges: [String?] = []
    func record(_ request: URLRequest) -> Int {
        lock.withLock {
            ranges.append(request.value(forHTTPHeaderField: "Range"))
            return ranges.count
        }
    }
    var observed: [String?] { lock.withLock { ranges } }
}

private let fastRide = DulcetPlaybackTransportRetryPolicy(delays: [0.01, 0.02], budget: 5)
private let partialHead = [
    "Content-Type": "audio/mpeg", "Content-Length": "3", "Content-Range": "bytes 0-2/960",
]
private func partialAnswer() -> ScriptedPlaybackURLProtocol.Response {
    .response(status: 206, headers: partialHead, body: Data("ID3".utf8))
}

/// Answers the first read, then `script` for every later one (by 1-based request number).
private func ridingResource(
    policy: DulcetPlaybackTransportRetryPolicy = fastRide,
    log: ScriptedRequestLog,
    script: @escaping @Sendable (Int) -> ScriptedPlaybackURLProtocol.Response
) -> DulcetURLSessionPlaybackResource {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
    ScriptedPlaybackURLProtocol.install { request in
        let number = log.record(request)
        return number == 1 ? partialAnswer() : script(number)
    }
    let validator = ShortBodyValidator(verdict: .accepted(
        contentInformation: .init(contentLength: 960, supportsByteRanges: true)
    ))
    return makeURLSessionResource(validator: validator, configuration: configuration, transportRetry: policy)
}

/// Serialized with the rest of the suite: they share the scripted protocol's one handler.
extension PlaybackResourceLoadingTests {
    @Test(arguments: [false, true])
    func pausedBusyReadWaitsForPlayOrRetirement(retire: Bool) async throws {
        let log = ScriptedRequestLog()
        let resource = ridingResource(log: log) { number in
            if number > 2 { return partialAnswer() }
            return .response(status: 429, headers: ["Retry-After": "1"], body: Data())
        }
        guard case .loaded = await load(resource) else { Issue.record("opening failed"); return }
        async let pending = load(resource)
        for _ in 0..<200 where log.observed.count < 2 { try await Task.sleep(for: .milliseconds(10)) }
        try await Task.sleep(for: .milliseconds(100))
        resource.setPlaybackPaused(true)
        resource.wakeTransportRetries(topologyChanged: true)
        try await Task.sleep(for: .milliseconds(1050))
        #expect(log.observed.count == 2)
        if retire {
            resource.cancelPlayback()
            guard case .cancelled = await pending else { Issue.record("retirement did not cancel"); return }
        } else {
            resource.setPlaybackPaused(false)
            guard case .loaded = await pending else { Issue.record("Play did not resume"); return }
            #expect(log.observed.count == 3)
        }
    }

    @Test
    func busyResponsesSpendTheSameTransportBudget() async {
        let log = ScriptedRequestLog()
        let resource = ridingResource(policy: .init(delays: [1], budget: 1.5), log: log) { number in
            if number > 3 { return partialAnswer() }
            return .response(status: 429, headers: ["Retry-After": "1"], body: Data())
        }
        guard case .loaded = await load(resource) else { Issue.record("opening failed"); return }
        let result = await load(resource)
        #expect(log.observed.count == 3)
        guard case .failed(.serverBusy, _) = result else {
            Issue.record("Repeated busy replies outlived the budget")
            return
        }
    }

    @Test
    func aNetworkLossOfAPlayingResourceIsAskedAgainWithTheSameRangeUntilItAnswers() async throws {
        let log = ScriptedRequestLog()
        let resource = ridingResource(log: log) { number in
            switch number {
            case 2: .failure(.networkConnectionLost)
            case 3: .failure(.notConnectedToInternet)
            case 4: .endedByLostConnection(status: 206, headers: [
                "Content-Type": "audio/mpeg", "Content-Length": "96", "Content-Range": "bytes 100-195/960",
            ], body: Data("ID3".utf8))
            default: partialAnswer()
            }
        }
        guard case .loaded = await load(resource) else { Issue.record("the first read did not load"); return }

        let outcome = await load(resource, range: .init(start: 100, endInclusive: 195))

        guard case .loaded = outcome else {
            Issue.record("a short network loss was not ridden out: \(outcome)")
            return
        }
        #expect(log.observed == ["bytes=0-2"] + Array(repeating: "bytes=100-195", count: 4))
        // Nothing was retired: the resource keeps answering.
        guard case .loaded = await load(resource, range: .init(start: 196, endInclusive: 291)) else {
            Issue.record("the resource was retired by a loss it rode out")
            return
        }
    }

    @Test
    func aResourceThatHasNeverAnsweredReportsALossAtOnce() async throws {
        // A server that is simply down is reported without a wait; only playing audio rides out.
        let log = ScriptedRequestLog()
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
        ScriptedPlaybackURLProtocol.install { request in
            _ = log.record(request)
            return .failure(.notConnectedToInternet)
        }
        let resource = makeURLSessionResource(
            validator: ShortBodyValidator(verdict: .rejected(error: .protocolViolation, refreshReason: nil)),
            configuration: configuration, transportRetry: fastRide)

        let outcome = await load(resource)

        guard case let .failed(error, refreshReason) = outcome else {
            Issue.record("a first read with no network did not fail")
            return
        }
        #expect(error == .transport)
        #expect(refreshReason == nil)
        #expect(log.observed.count == 1)
    }

    @Test(arguments: [
        URLError.Code.serverCertificateUntrusted,
        .serverCertificateHasBadDate,
        .serverCertificateHasUnknownRoot,
        .serverCertificateNotYetValid,
        .secureConnectionFailed,
        .internationalRoamingOff,
        .callIsActive,
        .dataNotAllowed,
        .badServerResponse,
        .cancelled,
    ])
    func aRefusalIsNeverAskedAgain(code: URLError.Code) async throws {
        let log = ScriptedRequestLog()
        let resource = ridingResource(log: log) { _ in .failure(code) }
        guard case .loaded = await load(resource) else { Issue.record("the first read did not load"); return }

        let outcome = await load(resource, range: .init(start: 100, endInclusive: 195))

        guard case .failed = outcome else {
            Issue.record("\(code) did not fail")
            return
        }
        #expect(log.observed.count == 2, "\(code) was asked again")
    }

    @Test
    func aLossThatOutlastsTheBudgetIsReportedAndRetiresTheResource() async throws {
        let log = ScriptedRequestLog()
        let resource = ridingResource(
            policy: .init(delays: [0.02], budget: 0.15), log: log
        ) { _ in .failure(.networkConnectionLost) }
        guard case .loaded = await load(resource) else { Issue.record("the first read did not load"); return }

        let outcome = await load(resource, range: .init(start: 100, endInclusive: 195))

        guard case let .failed(error, _) = outcome else {
            Issue.record("an endless loss was never reported")
            return
        }
        #expect(error == .transport)
        let asked = log.observed.count
        #expect(asked >= 3, "the loss was not asked again before it was reported")
        // Reported, the engine owns the next attempt: this resource asks nothing more.
        guard case .failed = await load(resource, range: .init(start: 196, endInclusive: 291)) else {
            Issue.record("a retired resource answered")
            return
        }
        #expect(log.observed.count == asked)
    }

    @Test
    func cancellingWhileWaitingToAskAgainEndsTheReadOnceAndAsksNothingMore() async throws {
        let log = ScriptedRequestLog()
        let resource = ridingResource(
            policy: .init(delays: [0.3], budget: 30), log: log
        ) { _ in .failure(.networkConnectionLost) }
        guard case .loaded = await load(resource) else { Issue.record("the first read did not load"); return }

        let outcomes = ResourceRetirementCapture()
        let operation = resource.load(.init(range: .init(start: 100, endInclusive: 195), requiresAudioSignature: false)) {
            outcomes.record($0)
        }
        let deadline = Date().addingTimeInterval(5)
        while log.observed.count < 2, Date() < deadline { try await Task.sleep(for: .milliseconds(5)) }
        try #require(log.observed.count == 2)
        operation.cancel()
        try await Task.sleep(for: .milliseconds(600))

        #expect(outcomes.count == 1)
        #expect(outcomes.cancelled)
        #expect(log.observed.count == 2)
    }
}

private func makeURLSessionResource(
    validator: any DulcetPlaybackResponseValidating,
    configuration: URLSessionConfiguration,
    transportRetry: DulcetPlaybackTransportRetryPolicy = .none
) -> DulcetURLSessionPlaybackResource {
    DulcetURLSessionPlaybackResource(
        expectedContainer: .mp3,
        authorizer: FixedPlaybackAuthorizer(
            url: URL(string: "https://source.invalid/stream?u=canary-user&t=canary-token&s=canary-salt")!
        ),
        validator: validator,
        redirectEvaluator: CredentialStrippingRedirectEvaluator(),
        sessionConfiguration: configuration,
        transportRetry: transportRetry
    )
}

private func load(
    _ resource: DulcetURLSessionPlaybackResource,
    range: DulcetPlaybackByteRange = .init(start: 0, endInclusive: 2)
) async -> DulcetPlaybackResourceLoadOutcome {
    let holder = PlaybackOperationHolder()
    return await withCheckedContinuation { continuation in
        holder.operation = resource.load(
            DulcetPlaybackResourceLoadRequest(
                range: range,
                requiresAudioSignature: true
            )
        ) { outcome in
            withExtendedLifetime(holder) {
                continuation.resume(returning: outcome)
            }
        }
    }
}

private final class PlaybackOperationHolder: @unchecked Sendable {
    var operation: (any DulcetPlaybackResourceLoadOperation)?
}

private final class ImmediatePlaybackOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    func cancel() {}
}

private final class FixedPlaybackAuthorizer: DulcetPlaybackRequestAuthorizing, @unchecked Sendable {
    let url: URL

    init(url: URL) {
        self.url = url
    }

    func authorize(
        range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        var request = URLRequest(url: url)
        request.setValue("bytes=\(range.start)-\(range.endInclusive)", forHTTPHeaderField: "Range")
        completion(.success(DulcetPlaybackAuthorizedRequest(request: request)))
        return ImmediatePlaybackOperation()
    }
}

private final class NegativeShapeValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    private let lock = NSLock()
    private let expectedLabel: String
    private var observations = 0

    init(expectedLabel: String) {
        self.expectedLabel = expectedLabel
    }

    var observationCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return observations
    }

    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        lock.lock()
        observations += 1
        lock.unlock()
        switch expectedLabel {
        case "envelope delivered at HTTP 200":
            #expect(response.statusCode == 200)
            #expect(String(decoding: response.body, as: UTF8.self).contains("subsonic-response"))
            return .rejected(error: .authentication, refreshReason: .unauthorized)
        case "bare HTTP error with no envelope":
            #expect(response.statusCode == 503)
            #expect(!String(decoding: response.body, as: UTF8.self).contains("subsonic-response"))
            return .rejected(error: .sourceUnavailable, refreshReason: .validationFailed)
        case "truncated successful audio body":
            #expect(response.statusCode == 200)
            #expect(response.body.count == 2)
            #expect(requiresAudioSignature)
            return .rejected(error: .protocolViolation, refreshReason: .validationFailed)
        default:
            Issue.record("unhandled negative-shape fixture")
            return .rejected(error: .protocolViolation, refreshReason: .validationFailed)
        }
    }
}

private final class AcceptingPlaybackValidator: DulcetPlaybackResponseValidating,
    @unchecked Sendable {
    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        #expect(response.statusCode == 206)
        #expect(response.body == Data("ID3".utf8))
        return .accepted(
            contentInformation: .init(contentLength: 3, supportsByteRanges: true)
        )
    }
}

private final class ShortBodyValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    private let lock = NSLock()
    private let verdict: DulcetPlaybackResponseValidation
    private var responses: [DulcetPlaybackHTTPResponse] = []

    init(verdict: DulcetPlaybackResponseValidation) {
        self.verdict = verdict
    }

    var observed: [DulcetPlaybackHTTPResponse] {
        lock.lock()
        defer { lock.unlock() }
        return responses
    }

    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        lock.lock()
        responses.append(response)
        lock.unlock()
        return verdict
    }
}

private final class TotalLengthValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    private let lock = NSLock()
    private let expected: Int64
    private var observations = 0

    private let container: DulcetAudioContainer?

    init(expected: Int64, container: DulcetAudioContainer? = nil) {
        self.container = container
        self.expected = expected
    }

    var observationCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return observations
    }

    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        lock.lock()
        observations += 1
        lock.unlock()
        #expect(response.contentLength == expected)
        return .accepted(
            contentInformation: .init(contentLength: expected, supportsByteRanges: true, container: container)
        )
    }
}

private final class CredentialStrippingRedirectEvaluator: DulcetPlaybackRedirectEvaluating,
    @unchecked Sendable {
    func evaluate(
        sourceURL: URL,
        proposedURL: URL,
        redirectsAlreadyFollowed: Int
    ) -> DulcetPlaybackRedirectDecision {
        guard sourceURL.scheme == "https" || proposedURL.scheme != "http" else {
            return .reject(.transport)
        }
        if sourceURL.host == proposedURL.host {
            return .followPreservingRequest
        }
        return .followStrippingQueryItems(["u", "t", "s"])
    }
}

private final class RedirectRequestObservations: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [URL] = []

    func append(_ url: URL) {
        lock.lock()
        storage.append(url)
        lock.unlock()
    }

    var urls: [URL] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }
}

private final class ScriptedPlaybackURLProtocol: URLProtocol, @unchecked Sendable {
    enum Response: Sendable {
        case response(status: Int, headers: [String: String], body: Data)
        /// The head and `body`, then the connection lost before the declared length arrived.
        case endedByLostConnection(status: Int, headers: [String: String], body: Data)
        case redirect(URL)
        case held(@Sendable () -> Void)
        /// No response at all: the connection could not be made or was refused at once.
        case failure(URLError.Code)
    }

    private static let lock = NSLock()
    private nonisolated(unsafe) static var handler: (@Sendable (URLRequest) -> Response)?

    static func install(_ handler: @escaping @Sendable (URLRequest) -> Response) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.lock.lock()
        let handler = Self.handler
        Self.lock.unlock()
        guard let handler, let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.badURL))
            return
        }
        switch handler(request) {
        case let .held(started):
            started()
        case let .failure(code):
            client?.urlProtocol(self, didFailWithError: URLError(code))
        case let .redirect(target):
            let response = HTTPURLResponse(
                url: url,
                statusCode: 302,
                httpVersion: "HTTP/1.1",
                headerFields: ["Location": target.absoluteString]
            )!
            client?.urlProtocol(
                self,
                wasRedirectedTo: URLRequest(url: target),
                redirectResponse: response
            )
        case let .response(status, headers, body):
            let response = HTTPURLResponse(
                url: url,
                statusCode: status,
                httpVersion: "HTTP/1.1",
                headerFields: headers
            )!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: body)
            client?.urlProtocolDidFinishLoading(self)
        case let .endedByLostConnection(status, headers, body):
            let response = HTTPURLResponse(
                url: url,
                statusCode: status,
                httpVersion: "HTTP/1.1",
                headerFields: headers
            )!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            guard !body.isEmpty else {
                client?.urlProtocol(self, didFailWithError: URLError(.networkConnectionLost))
                return
            }
            client?.urlProtocol(self, didLoad: body)
            // The loss is held until the session has handed the body over: an end close behind
            // bytes not yet handed over makes the session discard them (spec §28, 2026-10-01),
            // which no delegate can recover and which is not what these tests are about.
            failWhenDelivered(body.count, deadline: Date().addingTimeInterval(5))
        }
    }

    private func failWhenDelivered(_ count: Int, deadline: Date) {
        if (task?.countOfBytesReceived ?? 0) >= Int64(count) || Date() >= deadline {
            client?.urlProtocol(self, didFailWithError: URLError(.networkConnectionLost))
            return
        }
        RunLoop.current.perform { [self] in
            Thread.sleep(forTimeInterval: 0.005)
            failWhenDelivered(count, deadline: deadline)
        }
    }

    override func stopLoading() {}
}

private final class ResourceRetirementCapture: @unchecked Sendable {
    private let lock = NSLock()
    private var outcomes: [DulcetPlaybackResourceLoadOutcome] = []
    func record(_ outcome: DulcetPlaybackResourceLoadOutcome) { lock.withLock { outcomes.append(outcome) } }
    var count: Int { lock.withLock { outcomes.count } }
    var cancelled: Bool { lock.withLock { outcomes.count == 1 && { if case .cancelled = outcomes[0] { true } else { false } }() } }
}

private final class RetiringLoaderProxy: NSObject, AVAssetResourceLoaderDelegate, @unchecked Sendable {
    // Accessed only before installation or on the resource-loader serial queue.
    var delegate: DulcetAVAssetResourceLoaderDelegate?
    init(delegate: DulcetAVAssetResourceLoaderDelegate) { self.delegate = delegate }
    func resourceLoader(_ loader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource request: AVAssetResourceLoadingRequest) -> Bool {
        delegate?.resourceLoader(loader, shouldWaitForLoadingOfRequestedResource: request) ?? false
    }
    func resourceLoader(_ loader: AVAssetResourceLoader, didCancel request: AVAssetResourceLoadingRequest) {
        delegate?.resourceLoader(loader, didCancel: request)
    }
}

private final class SuspendedLoaderResource: DulcetPlaybackResourceLoading, @unchecked Sendable {
    private let lock = NSLock()
    private var completions: [@Sendable (DulcetPlaybackResourceLoadOutcome) -> Void] = []
    private var operations: [SuspendedLoaderOperation] = []
    var description: String { "SuspendedLoaderResource" }
    var loadCount: Int { lock.withLock { operations.count } }
    var cancelCount: Int { lock.withLock { operations.reduce(0) { $0 + $1.cancelCount } } }
    func load(_ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        let operation = SuspendedLoaderOperation()
        lock.withLock { completions.append(completion); operations.append(operation) }
        return operation
    }
    func completeLate() {
        for completion in lock.withLock({ completions }) {
            completion(.cancelled)
            completion(.loaded(data: Data("late".utf8),
                contentInformation: .init(contentLength: 4, supportsByteRanges: true)))
        }
    }
    func cancelAgain() { for operation in lock.withLock({ operations }) { operation.cancel() } }
}

private final class SuspendedLoaderOperation: DulcetPlaybackResourceLoadOperation, @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false
    var cancelCount: Int { lock.withLock { cancelled ? 1 : 0 } }
    func cancel() { lock.withLock { cancelled = true } }
}

private final class LoaderRetirementTrace: @unchecked Sendable {
    private let lock = NSLock()
    private var events: [DulcetPlaybackResourceLoaderTraceEvent] = []
    private var failures = 0
    func record(_ event: DulcetPlaybackResourceLoaderTraceEvent) { lock.withLock { events.append(event) } }
    func recordFailure() { lock.withLock { failures += 1 } }
    var failureCount: Int { lock.withLock { failures } }
    var diagnostic: String { lock.withLock { events.map { String(describing: $0) }.joined(separator: "; ") } }
    var startedCount: Int { lock.withLock { events.filter { if case .started = $0 { true } else { false } }.count } }
    var cancelledCount: Int { lock.withLock { events.filter { if case .cancelled = $0 { true } else { false } }.count } }
    var terminalCount: Int {
        lock.withLock { events.filter {
            switch $0 { case .finished, .cancelled, .failed: true; default: false }
        }.count }
    }
}


/// These fixtures close the actual TCP connection, rather than synthesizing a URL loading error.
/// The accepting validator makes HTTP framing the only possible reason for rejecting the body.
@Suite(.serialized)
struct ChunkedMediaTransferTests {
    @Test(arguments: ChunkedMediaEnding.allCases, ["/rest/stream.view", "/api/media/song"])
    func playbackAndCacheRequireTheFinalChunk(ending: ChunkedMediaEnding, path: String) async throws {
        let server = try ChunkedMediaServer(ending: ending)
        defer { server.stop() }
        let observations = ChunkedMediaObservations()
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ChunkedMediaAuthorizer(url: server.url(path)), validator: ChunkedMediaValidator(),
            redirectEvaluator: ChunkedMediaRedirectEvaluator())
        let cached = DulcetCachingPlaybackResource(source: resource) { _, data, _ in observations.record(data) }
        let holder = ChunkedMediaOperationHolder()
        let outcome = await withCheckedContinuation { continuation in
            holder.operation = cached.load(.init(range: .init(start: 0, endInclusive: 262_143),
                requiresAudioSignature: true)) { continuation.resume(returning: $0) }
        }
        withExtendedLifetime(holder) {}
        if ending.isComplete {
            guard case let .loaded(data, information) = outcome else {
                Issue.record("complete chunked playback failed")
                return
            }
            #expect(data == ChunkedMediaServer.body)
            #expect(information.contentLength == Int64(data.count))
            #expect(observations.bytes == ChunkedMediaServer.body)
        } else {
            guard case .failed(error: .transport, refreshReason: nil) = outcome else {
                Issue.record("incomplete chunked playback was accepted")
                return
            }
            #expect(observations.bytes.isEmpty, "incomplete media must never reach the cache writer")
        }
        #expect(server.requestCount > 0, "the real socket fixture must receive the media request")
    }

    @Test
    func strictTransportPreservesTheAuthorizedVirtualHost() async throws {
        let server = try ChunkedMediaServer(ending: .complete)
        defer { server.stop() }
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ChunkedMediaAuthorizer(url: server.url("/rest/stream.view"), host: "media.example.invalid"),
            validator: ChunkedMediaValidator(), redirectEvaluator: ChunkedMediaRedirectEvaluator())
        guard case .loaded = await load(resource) else { Issue.record("virtual host request failed"); return }
        #expect(server.requestHeaders.contains { $0.contains("Host: media.example.invalid\r\n") })
    }

    @Test
    func explicitProxyPolicyDoesNotBecomeADirectMediaConnection() async throws {
        let server = try ChunkedMediaServer(ending: .complete)
        defer { server.stop() }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.connectionProxyDictionary = ["HTTPEnable": 1, "HTTPProxy": "proxy.example.invalid", "HTTPPort": 8080]
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ChunkedMediaAuthorizer(url: server.url("/rest/stream.view")),
            validator: ChunkedMediaValidator(), redirectEvaluator: ChunkedMediaRedirectEvaluator(),
            sessionConfiguration: configuration)
        guard case .failed(error: .transport, refreshReason: nil) = await load(resource) else {
            Issue.record("an unsupported proxy did not fail closed"); return
        }
        #expect(server.requestCount == 0)
    }

    @Test(arguments: [false, true])
    func strictTransportRoutesRedirectsThroughTheExistingCredentialPolicy(crossOrigin: Bool) async throws {
        let source = try ChunkedMediaServer(ending: .complete)
        let other = try ChunkedMediaServer(ending: .complete)
        defer { source.stop(); other.stop() }
        let destination = crossOrigin ? other : source
        let target = destination.url("/rest/stream.view?u=redirect-user-canary&t=redirect-token-canary&s=redirect-salt-canary&object-signature=keep")
        source.redirect(to: target)
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: FixedPlaybackAuthorizer(url: source.url("/redirect")),
            validator: ChunkedMediaValidator(), redirectEvaluator: LoopbackCredentialRedirectEvaluator())
        let outcome = await load(resource)
        guard case let .loaded(data, _) = outcome else { Issue.record("strict redirect did not load: \(outcome); sourceRequests=\(source.requestCount) destinationRequests=\(destination.requestCount)"); return }
        #expect(data == ChunkedMediaServer.body)
        let requests = destination.requestTargets.filter { !$0.hasPrefix("/redirect") }
        #expect(requests.count == 1)
        #expect(requests[0].contains("object-signature=keep"))
        for canary in ["redirect-user-canary", "redirect-token-canary", "redirect-salt-canary"] {
            #expect(requests[0].contains(canary) == !crossOrigin)
        }
    }

    /// A source protocol hands its client a redirect, then retires without response or
    /// terminal callbacks that could accidentally complete the client's redirected task.
    @Test
    func strictRedirectRetiresTheSourceWithoutCompletingTheTask() throws {
        let source = try ChunkedMediaServer(ending: .complete)
        let target = try ChunkedMediaServer(ending: .complete)
        defer { source.stop(); target.stop() }
        source.redirect(to: target.url("/rest/stream.view"))
        let client = StrictRedirectClient()
        let proto = DulcetStrictMediaURLProtocol(request: URLRequest(url: source.url("/redirect")),
                                                cachedResponse: nil, client: client)
        proto.startLoading()
        #expect(client.redirected.wait(timeout: .now() + 5) == .success)
        proto.queue.sync {} // the entire redirect callback batch has returned
        #expect(client.events == ["redirect"], "source callbacks must not finish the redirected task")
        proto.stopLoading()
        proto.queue.sync {}
        #expect(client.events == ["redirect"], "retiring the source must remain silent")
        #expect(source.requestCount == 1)
        #expect(target.requestCount == 0, "the URL loading client owns the destination request")
    }

    /// A redirected task must load the media body even when the target response is delayed.
    @Test(arguments: [false, true])
    func strictRedirectWaitsForTheDestinationResponse(crossOrigin: Bool) async throws {
        let source = try ChunkedMediaServer(ending: .complete)
        let other = try ChunkedMediaServer(ending: .complete)
        defer { source.stop(); other.stop() }
        let destination = crossOrigin ? other : source
        destination.mediaDelay = 0.2
        source.redirect(to: destination.url("/rest/stream.view?u=user-canary&t=token-canary&s=salt-canary&object-signature=keep"))
        let evaluator = LoopbackCredentialRedirectEvaluator()
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: FixedPlaybackAuthorizer(url: source.url("/redirect")),
            validator: ChunkedMediaValidator(), redirectEvaluator: evaluator)
        let outcome = await load(resource)
        guard case let .loaded(data, _) = outcome else {
            Issue.record("held redirect failed: \(outcome); decisions=\(evaluator.decisionCount) source=\(source.requestCount) destination=\(destination.requestCount)")
            return
        }
        #expect(data == ChunkedMediaServer.body)
        #expect(evaluator.decisionCount == 1)
        let targets = destination.requestTargets.filter { !$0.hasPrefix("/redirect") }
        #expect(targets.count == 1)
        #expect(targets.first?.contains("object-signature=keep") == true)
        for canary in ["user-canary", "token-canary", "salt-canary"] {
            #expect(targets.first?.contains(canary) == !crossOrigin)
        }
    }

    @Test
    func activeTransfersCanLastLongerThanTheirIdleTimeout() async throws {
        // The body takes about 1.3 s, longer than the idle timeout, and each pause is an eighth of it. At
        // 0.3 s one late piece on a loaded test Mac was enough to fail.
        let timeout = 1.0
        let server = try ChunkedMediaServer(ending: .complete, trickleInterval: 0.12)
        defer { server.stop() }
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ChunkedMediaAuthorizer(url: server.url("/rest/stream.view"), timeout: timeout),
            validator: ChunkedMediaValidator(), redirectEvaluator: ChunkedMediaRedirectEvaluator())
        let start = ContinuousClock.now
        guard case let .loaded(data, _) = await load(resource) else { Issue.record("an active transfer hit a total-duration deadline"); return }
        #expect(data == ChunkedMediaServer.body)
        #expect(start.duration(to: .now) > .seconds(timeout))
    }

    @Test
    func rejectedRedirectFailsWithoutFollowingTheTarget() async throws {
        let source = try ChunkedMediaServer(ending: .complete)
        let target = try ChunkedMediaServer(ending: .complete)
        defer { source.stop(); target.stop() }
        source.redirect(to: target.url("/rest/stream.view"))
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ChunkedMediaAuthorizer(url: source.url("/redirect")),
            validator: ChunkedMediaValidator(), redirectEvaluator: ChunkedMediaRedirectEvaluator())
        guard case .failed(error: .transport, refreshReason: nil) = await load(resource) else {
            Issue.record("a rejected media redirect must fail without waiting for its body"); return
        }
        #expect(target.requestCount == 0)
    }

    @Test(arguments: ChunkedMediaEnding.allCases, ["/rest/download.view", "/api/media/song"])
    func downloadDelegateRequiresTheFinalChunk(ending: ChunkedMediaEnding, path: String) async throws {
        let server = try ChunkedMediaServer(ending: ending)
        defer { server.stop() }
        let delegate = ChunkedDownloadDelegate()
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        DulcetMediaTransport.requireCompleteHTTPBodies(in: configuration)
        let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let result = await withCheckedContinuation { continuation in
            delegate.completion = { continuation.resume(returning: $0) }
            session.downloadTask(with: server.url(path)).resume()
        }
        if ending.isComplete {
            #expect(result.body == ChunkedMediaServer.body)
            #expect(result.errorCode == nil)
        } else {
            #expect(result.body == nil, "the delegate must not deliver a promotable download file")
            #expect(result.errorCode == NSURLErrorNetworkConnectionLost)
        }
        #expect(server.requestCount > 0, "the real socket fixture must receive the media request")
    }
}

enum ChunkedMediaEnding: CaseIterable, Sendable {
    case complete, chunkBoundary, midChunk, completeWithExtensionsAndTrailers, incompleteTrailers
    var isComplete: Bool { self == .complete || self == .completeWithExtensionsAndTrailers }
}

private final class ChunkedMediaOperationHolder: @unchecked Sendable {
    var operation: (any DulcetPlaybackResourceLoadOperation)?
}

private final class ChunkedMediaObservations: @unchecked Sendable {
    private let lock = NSLock()
    private var storage = Data()
    var bytes: Data { lock.withLock { storage } }
    func record(_ data: Data) { lock.withLock { storage.append(data) } }
}

private final class ChunkedMediaAuthorizer: DulcetPlaybackRequestAuthorizing, @unchecked Sendable {
    let url: URL
    let host: String?
    let timeout: TimeInterval
    init(url: URL, host: String? = nil, timeout: TimeInterval = 5) { self.url = url; self.host = host; self.timeout = timeout }
    func authorize(range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        var request = URLRequest(url: url)
        request.timeoutInterval = timeout
        if let host { request.setValue(host, forHTTPHeaderField: "Host") }
        request.setValue("bytes=\(range.start)-\(range.endInclusive)", forHTTPHeaderField: "Range")
        completion(.success(.init(request: request)))
        return ChunkedMediaOperation()
    }
}
private final class ChunkedMediaOperation: DulcetPlaybackResourceLoadOperation, @unchecked Sendable {
    func cancel() {}
}
private final class ChunkedMediaValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        .accepted(contentInformation: .init(contentLength: Int64(response.body.count), supportsByteRanges: false))
    }
}
private final class ChunkedMediaRedirectEvaluator: DulcetPlaybackRedirectEvaluating, @unchecked Sendable {
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision {
        .reject(.transport)
    }
}

private struct ChunkedDownloadResult: Sendable {
    let body: Data?
    let errorCode: Int?
}
private final class ChunkedDownloadDelegate: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    var completion: (@Sendable (ChunkedDownloadResult) -> Void)?
    private var body: Data?
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        body = try? Data(contentsOf: location)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        completion?(.init(body: body, errorCode: (error as NSError?)?.code))
    }
}

private final class ChunkedMediaServer: @unchecked Sendable {
    static let body = Data("ID3chunked-media-body".utf8)
    private let ending: ChunkedMediaEnding
    private let trickleInterval: TimeInterval?
    private let status: Int
    private let listener: NWListener
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.chunked-media")
    private let lock = NSLock()
    private var requests = 0
    private var targets: [String] = []
    private var receivedHeaders: [String] = []
    var requestHeaders: [String] { lock.withLock { receivedHeaders } }
    var mediaDelay: TimeInterval = 0
    private var redirectTarget: URL?
    var requestTargets: [String] { lock.withLock { targets } }
    func redirect(to target: URL) { lock.withLock { redirectTarget = target } }
    var requestCount: Int { lock.withLock { requests } }
    func url(_ path: String) -> URL { URL(string: "http://127.0.0.1:\(listener.port!.rawValue)\(path)")! }
    init(ending: ChunkedMediaEnding, trickleInterval: TimeInterval? = nil, status: Int = 200) throws {
        self.status = status
        self.trickleInterval = trickleInterval
        self.ending = ending
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: parameters)
        let ready = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { if case .ready = $0 { ready.signal() } }
        listener.newConnectionHandler = { [weak self] connection in
            connection.start(queue: self?.queue ?? .global())
            self?.receive(connection, accumulated: Data())
        }
        listener.start(queue: queue)
        guard ready.wait(timeout: .now() + 5) == .success else {
            listener.cancel()
            throw URLError(.cannotConnectToHost)
        }
    }
    func stop() { listener.cancel() }
    private func receive(_ connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, done, error in
            guard let self else { connection.cancel(); return }
            var request = accumulated
            if let data { request.append(data) }
            guard request.range(of: Data("\r\n\r\n".utf8)) != nil else {
                if done || error != nil { connection.cancel() } else { receive(connection, accumulated: request) }
                return
            }
            let target = String(decoding: request, as: UTF8.self).split(separator: " ").dropFirst().first.map(String.init) ?? ""
            let redirect = lock.withLock {
                requests += 1; targets.append(target)
                receivedHeaders.append(String(decoding: request, as: UTF8.self))
                return target.hasPrefix("/redirect") ? redirectTarget : nil
            }
            if let redirect {
                let wire = Data("HTTP/1.1 302 Found\r\nLocation: \(redirect.absoluteString)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8)
                connection.send(content: wire, contentContext: .finalMessage, isComplete: true,
                    completion: .contentProcessed { _ in connection.cancel() })
                return
            }
            let retryAfter = status == 429 ? "Retry-After: 7\r\n" : ""
            var wire = Data("HTTP/1.1 \(status) Response\r\n\(retryAfter)Content-Type: audio/mpeg\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".utf8)
            if ending == .completeWithExtensionsAndTrailers || ending == .incompleteTrailers {
                wire.append(Data("3;first=chunk\r\nID3\r\n\(String(Self.body.count - 3, radix: 16));last=chunk\r\n".utf8))
                wire.append(Self.body.dropFirst(3))
                wire.append(Data("\r\n0\r\nX-Media-Test: complete\r\n".utf8))
                if ending.isComplete { wire.append(Data("\r\n".utf8)) }
                connection.send(content: wire, contentContext: .finalMessage, isComplete: true,
                    completion: .contentProcessed { _ in connection.cancel() })
                return
            }
            wire.append(Data("\(String(Self.body.count, radix: 16))\r\n".utf8))
            wire.append(ending == .midChunk ? Self.body.prefix(5) : Self.body)
            if ending != .midChunk { wire.append(Data("\r\n".utf8)) }
            if ending.isComplete { wire.append(Data("0\r\n\r\n".utf8)) }
            if let trickleInterval {
                let header = Data(wire.prefix(wire.count - Self.body.count - 7))
                connection.send(content: header, completion: .contentProcessed { [weak self] error in
                    guard error == nil, let self else { connection.cancel(); return }
                    sendTrickle(Self.body, connection: connection, interval: trickleInterval)
                })
            }
            else {
                let delayedWire = wire
                queue.asyncAfter(deadline: .now() + mediaDelay) {
                    connection.send(content: delayedWire, contentContext: .finalMessage, isComplete: true,
                        completion: .contentProcessed { _ in connection.cancel() })
                }
            }
        }
    }
    private func sendTrickle(_ data: Data, connection: NWConnection, interval: TimeInterval) {
        let count = min(2, data.count)
        let rest = Data(data.dropFirst(count))
        var piece = Data(data.prefix(count))
        if rest.isEmpty { piece.append(Data("\r\n0\r\n\r\n".utf8)) }
        connection.send(content: piece, contentContext: rest.isEmpty ? .finalMessage : .defaultMessage,
            isComplete: true, completion: .contentProcessed { [weak self] error in
                guard error == nil, !rest.isEmpty, let self else { connection.cancel(); return }
                queue.asyncAfter(deadline: .now() + interval) { self.sendTrickle(rest, connection: connection, interval: interval) }
            })
    }
}

private final class LoopbackCredentialRedirectEvaluator: DulcetPlaybackRedirectEvaluating, @unchecked Sendable {
    private let lock = NSLock()
    private var decisions = 0
    var decisionCount: Int { lock.withLock { decisions } }
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision {
        lock.withLock { decisions += 1 }
        guard redirectsAlreadyFollowed < 8, !(sourceURL.scheme == "https" && proposedURL.scheme == "http") else { return .reject(.transport) }
        if sourceURL.host == proposedURL.host && sourceURL.port == proposedURL.port && sourceURL.scheme == proposedURL.scheme { return .followPreservingRequest }
        return .followStrippingQueryItems(["u", "t", "s"])
    }
}

@Suite(.serialized)
struct PlaybackPreparedRouteRevocationTests {
    @Test
    func revokedPreparedCompletionDispatchesZeroBytesToNativeURLSession() async throws {
        let server = try ChunkedMediaServer(ending: .complete)
        defer { server.stop() }
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: PreparedRouteAuthorizer(url: server.url("/rest/stream.view"),
                base: "https://localhost:443/base", generation: 7),
            validator: ChunkedMediaValidator(), redirectEvaluator: PreparedRouteEvaluator(current: false))
        guard case .failed(error: .transport, refreshReason: nil) = await load(resource) else {
            Issue.record("revoked prepared completion reached the executor"); return
        }
        #expect(server.requestCount == 0)
    }

    /// Drives both merged contracts through real sockets: a captured route uses the scoped
    /// evaluator after the strict source hands off, and revocation refuses the destination.
    @Test(arguments: [false, true])
    func strictRedirectKeepsItsPreparedRouteAndGeneration(revokeAtRedirect: Bool) async throws {
        let source = try ChunkedMediaServer(ending: .complete)
        let target = try ChunkedMediaServer(ending: .complete)
        defer { source.stop(); target.stop() }
        target.mediaDelay = 0.2
        source.redirect(to: target.url("/rest/stream.view?u=user-canary&t=token-canary&s=salt-canary&object-signature=keep"))
        let base = "https://media.example.invalid/base"
        let evaluator = CapturedRouteRedirectEvaluator(base: base, generation: 41, revokeAtRedirect: revokeAtRedirect)
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 2
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: PreparedRouteAuthorizer(url: source.url("/redirect"), base: base, generation: 41),
            validator: ChunkedMediaValidator(), redirectEvaluator: evaluator, sessionConfiguration: configuration)
        let outcome = await load(resource)
        if revokeAtRedirect {
            guard case .failed(error: .transport, refreshReason: nil) = outcome else {
                Issue.record("revoked redirect was not terminal: \(outcome)"); return
            }
            #expect(target.requestCount == 0, "a route revoked at handoff must dispatch no destination bytes")
        } else {
            guard case let .loaded(bytes, _) = outcome else {
                Issue.record("scoped redirect did not deliver destination bytes: \(outcome)"); return
            }
            #expect(bytes == ChunkedMediaServer.body)
            #expect(target.requestCount == 1)
            #expect(target.requestTargets.first == "/rest/stream.view?object-signature=keep")
        }
        #expect(source.requestCount == 1)
        #expect(evaluator.scopedCalls == 1)
        #expect(evaluator.unscopedCalls == 0, "prepared requests must never borrow the unscoped evaluator")
        #expect(evaluator.capturedBase == base)
        #expect(evaluator.capturedGeneration == 41)
    }

    @Test
    func currentLegacyPinnedHostnameCanStillUseItsNumericNativeURL() async throws {
        let server = try ChunkedMediaServer(ending: .complete)
        defer { server.stop() }
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: PreparedRouteAuthorizer(url: server.url("/rest/stream.view"),
                base: "http://media.example.invalid/base", generation: -1),
            validator: ChunkedMediaValidator(), redirectEvaluator: PreparedRouteEvaluator(current: true))
        guard case let .loaded(bytes, _) = await load(resource) else {
            Issue.record("legacy pinned native URL was rejected"); return
        }
        #expect(bytes == ChunkedMediaServer.body)
        #expect(server.requestCount == 1)
    }
}

private final class PreparedRouteAuthorizer: DulcetPlaybackRequestAuthorizing, @unchecked Sendable {
    let url: URL
    let base: String
    let generation: Int64
    init(url: URL, base: String, generation: Int64) { self.url = url; self.base = base; self.generation = generation }
    func authorize(range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        let request = URLRequest(url: url)
        // Match the asynchronous native preparation callback, after its lease was revoked.
        Task { completion(.success(.init(request: request, routeBaseURL: base, routeGeneration: generation))) }
        return ChunkedMediaOperation()
    }
}
private final class PreparedRouteEvaluator: DulcetPlaybackScopedRedirectEvaluating, @unchecked Sendable {
    private let lock = NSLock()
    private var current: Bool
    init(current: Bool) { self.current = current }
    func setCurrent(_ value: Bool) { lock.withLock { current = value } }
    func isCurrent(routeBaseURL: String, routeGeneration: Int64) -> Bool { lock.withLock { current } }
    func evaluate(routeBaseURL: String, routeGeneration: Int64, sourceURL: URL,
        proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision { .reject(.transport) }
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision { .reject(.transport) }
}

/// Records the real strict protocol's client callbacks without URLSession's timing-dependent
/// filtering. The protocol's serial queue supplies a deterministic boundary after the redirect.
private final class StrictRedirectClient: NSObject, URLProtocolClient, @unchecked Sendable {
    let redirected = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var storage: [String] = []
    var events: [String] { lock.withLock { storage } }
    private func record(_ event: String) { lock.withLock { storage.append(event) } }
    func urlProtocol(_ proto: URLProtocol, wasRedirectedTo request: URLRequest, redirectResponse: URLResponse) {
        record("redirect"); redirected.signal()
    }
    func urlProtocol(_ proto: URLProtocol, didReceive response: URLResponse, cacheStoragePolicy policy: URLCache.StoragePolicy) { record("response") }
    func urlProtocol(_ proto: URLProtocol, didLoad data: Data) { record("data") }
    func urlProtocolDidFinishLoading(_ proto: URLProtocol) { record("finish") }
    func urlProtocol(_ proto: URLProtocol, didFailWithError error: Error) { record("failure") }
    func urlProtocol(_ proto: URLProtocol, cachedResponseIsValid cachedResponse: CachedURLResponse) { record("cache") }
    func urlProtocol(_ proto: URLProtocol, didReceive challenge: URLAuthenticationChallenge) { record("challenge") }
    func urlProtocol(_ proto: URLProtocol, didCancel challenge: URLAuthenticationChallenge) { record("challenge-cancel") }
}

/// The unscoped path deliberately refuses every request. Only the original captured route
/// may follow; revocation advances authority before evaluating that same redirect.
private final class CapturedRouteRedirectEvaluator: DulcetPlaybackScopedRedirectEvaluating, @unchecked Sendable {
    private let lock = NSLock()
    private let base: String
    private let generation: Int64
    private let revokeAtRedirect: Bool
    private var scoped = 0
    private var unscoped = 0
    private var receivedBase: String?
    private var receivedGeneration: Int64?
    var scopedCalls: Int { lock.withLock { scoped } }
    var unscopedCalls: Int { lock.withLock { unscoped } }
    var capturedBase: String? { lock.withLock { receivedBase } }
    var capturedGeneration: Int64? { lock.withLock { receivedGeneration } }
    init(base: String, generation: Int64, revokeAtRedirect: Bool) {
        self.base = base; self.generation = generation; self.revokeAtRedirect = revokeAtRedirect
    }
    func isCurrent(routeBaseURL: String, routeGeneration: Int64) -> Bool {
        routeBaseURL == base && routeGeneration == generation
    }
    func evaluate(routeBaseURL: String, routeGeneration: Int64, sourceURL: URL,
        proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision {
        lock.withLock {
            scoped += 1; receivedBase = routeBaseURL; receivedGeneration = routeGeneration
        }
        let currentGeneration = revokeAtRedirect ? generation + 1 : generation
        guard routeBaseURL == base, routeGeneration == currentGeneration,
              redirectsAlreadyFollowed == 0 else { return .reject(.transport) }
        return .followStrippingQueryItems(["u", "t", "s"])
    }
    func evaluate(sourceURL: URL, proposedURL: URL,
        redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision {
        lock.withLock { unscoped += 1 }
        return .reject(.transport)
    }
}


@Suite(.serialized)
struct PlaybackRouteAttemptFeedbackTests {
    @Test
    func failedNativeBodyReportsCapturedAttemptBeforeRecoveryAndCancellationStaysClosed() async throws {
        let server = try ChunkedMediaServer(ending: .midChunk)
        defer { server.stop() }
        let authorizer = RouteFeedbackAuthorizer(url: server.url("/rest/stream.view"))
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3, authorizer: authorizer,
            validator: ChunkedMediaValidator(), redirectEvaluator: PreparedRouteEvaluator(current: true))
        let capture = ResourceRetirementCapture()
        let operation = resource.load(.init(range: .init(start: 0, endInclusive: 2), requiresAudioSignature: true)) {
            capture.record($0)
        }
        for _ in 0..<500 {
            if authorizer.reported != nil { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(authorizer.reported == .init(base: "https://media.example.invalid/music", generation: 19, attempt: 24))
        #expect(server.requestCount == 1)
        #expect(capture.count == 0, "Queue recovery must wait until the selector has consumed this attempt's failure")
        operation.cancel()
        authorizer.releaseFeedback()
        for _ in 0..<100 {
            if capture.count > 0 { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(capture.count == 1)
        #expect(capture.cancelled, "A late selector callback cannot revive a cancelled native load")
    }

    @Test(arguments: [401, 403, 429])
    func answeredSemanticFailureNeverCyclesAliasesEvenWhenItsBodyIsLost(status: Int) async throws {
        let server = try ChunkedMediaServer(ending: .midChunk, status: status)
        defer { server.stop() }
        let authorizer = RouteFeedbackAuthorizer(url: server.url("/rest/stream.view"), holdFeedback: false)
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3, authorizer: authorizer,
            validator: SemanticRefusalValidator(), redirectEvaluator: PreparedRouteEvaluator(current: true))
        let expected: DulcetPlaybackFailure = status == 401 ? .authentication : status == 403 ? .forbidden : .serverBusy(retryAfter: 7)
        guard case let .failed(error, _) = await load(resource) else { Issue.record("Semantic refusal did not fail"); return }
        #expect(error == expected)
        #expect(server.requestCount == 1)
        #expect(authorizer.reported == nil)
    }
}

private final class RouteFeedbackAuthorizer: DulcetPlaybackRequestAuthorizing,
    DulcetPlaybackRouteFailureReporting, @unchecked Sendable {
    struct Report: Equatable { let base: String; let generation: Int64; let attempt: Int64 }
    private let lock = NSLock()
    private let url: URL
    private var report: Report?
    private let holdFeedback: Bool
    private var feedback: (@Sendable () -> Void)?
    var reported: Report? { lock.withLock { report } }
    init(url: URL, holdFeedback: Bool = true) { self.url = url; self.holdFeedback = holdFeedback }
    func authorize(range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        completion(.success(.init(request: URLRequest(url: url), routeBaseURL: "https://media.example.invalid/music",
            routeGeneration: 19, routeAttemptGeneration: 24)))
        return ChunkedMediaOperation()
    }
    func reportTransportFailure(routeBaseURL: String, routeGeneration: Int64, routeAttemptGeneration: Int64,
        completion: @escaping @Sendable () -> Void) {
        lock.withLock {
            report = .init(base: routeBaseURL, generation: routeGeneration, attempt: routeAttemptGeneration)
            if holdFeedback { feedback = completion }
        }
        if !holdFeedback { completion() }
    }
    func releaseFeedback() {
        let callback = lock.withLock { let value = feedback; feedback = nil; return value }
        callback?()
    }
}

private final class SemanticRefusalValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        #expect([401, 403, 429].contains(response.statusCode), "Actual strict socket response must reach semantic validation")
        if response.statusCode == 429 { #expect(response.retryAfter == "7") }
        let failure: DulcetPlaybackFailure = response.statusCode == 401 ? .authentication : response.statusCode == 403 ? .forbidden : .serverBusy(retryAfter: 7)
        return .rejected(error: failure, refreshReason: nil)
    }
}


@Suite
struct PlaybackTransferStorageTests {
    @Test
    func progressiveReceiverOwnsTheOnlyCompleteBodyAndSuppliesTerminalValidation() {
        let body = Data(repeating: 0x49, count: 2_097_152)
        var transfer = PlaybackTransfer(completion: { _, _, _, _ in }, cancellation: {},
            receive: { _, _ in }, bodySnapshot: { body })
        transfer.retain(Data(body.prefix(1_048_576)))
        transfer.retain(Data(body.suffix(1_048_576)))
        #expect(transfer.body.isEmpty,
            "The URLSession transfer must not retain a second complete progressive body")
        #expect(transfer.completedBody == body,
            "Terminal validation still receives the full representation from its progressive owner")
    }

    @Test
    func ordinaryBufferedTransferRetainsEveryByteForTerminalValidation() {
        let prefix = Data("ID3".utf8), suffix = Data(repeating: 0x49, count: 65_536)
        var transfer = PlaybackTransfer(completion: { _, _, _, _ in }, cancellation: {}, receive: nil)
        transfer.retain(prefix); transfer.retain(suffix)
        #expect(transfer.body == prefix + suffix)
        #expect(transfer.completedBody == prefix + suffix)
    }
}

@Suite(.serialized)
struct ProgressivePlaybackResourceTests {
    @Test
    func firstPacketFollowedBySilenceReportsWeakOpening() async throws {
        let server = try HeldExactMediaServer(prefixCount: 1024)
        defer { server.stop() }
        let capture = ProgressiveCapture()
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ProgressiveAuthorizer(url: server.url), validator: ProgressiveValidator(),
            redirectEvaluator: ProgressiveRedirectEvaluator(), sessionConfiguration: .ephemeral,
            throughputSample: { speed, length in
                #expect(speed > 0 && speed < 256)
                #expect(length == 131_072)
                capture.receive(Data([1]))
            })
        let operation = resource.load(.init(range: .init(start: 0, endInclusive: 131_071),
            requiresAudioSignature: true)) { _ in }
        defer { operation.cancel() }
        try #require(await waitFor { server.prefixSent })
        try await Task.sleep(for: .seconds(1))
        #expect(capture.byteCount == 0)
        #expect(await waitFor { capture.byteCount == 1 })
        #expect(server.requestCount == 1)
    }


    @Test
    func exactFramedMediaPublishesValidatedBytesBeforeEndOfBody() async throws {
        let server = try HeldExactMediaServer()
        defer { server.stop() }
        let capture = ProgressiveCapture()
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ProgressiveAuthorizer(url: server.url), validator: ProgressiveValidator(),
            redirectEvaluator: ProgressiveRedirectEvaluator(), sessionConfiguration: .ephemeral, streamsWholeResponses: true)
        let operation = resource.loadProgressively(.init(range: .init(start: 0, endInclusive: 131_071), requiresAudioSignature: true),
            receive: { data, _ in capture.receive(data) }, completion: { capture.finish($0) })
        defer { operation.cancel() }
        try #require(await waitFor { server.prefixSent }, "The real TCP fixture must positively deliver its held prefix")
        let progressedBeforeEOF = await waitFor { capture.byteCount > 0 }
        #expect(progressedBeforeEOF, "An exact-framed cold stream must reach the player before its suffix/EOF")
        #expect(capture.terminalCount == 0, "A held stream is not complete")
        server.finish()
        try #require(await waitFor { capture.terminalCount == 1 })
        #expect(capture.byteCount == HeldExactMediaServer.body.count)
        #expect(capture.loaded)
        #expect(server.requestCount == 1)
    }

    @Test
    func aCutAfterPositiveBytesFailsOnceAndNeverReauthorizesTheAttempt() async throws {
        let server = try HeldExactMediaServer(); defer { server.stop() }
        let resource = makeResource(server)
        let capture = ProgressiveCapture()
        let operation = load(resource, capture); defer { operation.cancel() }
        try #require(await waitFor { capture.byteCount > 0 })
        server.cut()
        try #require(await waitFor { capture.terminalCount == 1 })
        let delivered = capture.byteCount
        let retry = ProgressiveCapture()
        let second = load(resource, retry); defer { second.cancel() }
        try #require(await waitFor { retry.terminalCount == 1 })
        #expect(!capture.loaded && !retry.loaded)
        #expect(retry.byteCount == 0)
        #expect(server.requestCount == 1, "A failed prepared attempt cannot silently replay on another route")
        #expect(capture.byteCount == delivered && capture.terminalCount == 1)
    }

    @Test
    func pendingRouteFeedbackCannotReplayTheAlreadyDeliveredPrefixToANewSubscriber() async throws {
        let server = try HeldExactMediaServer(); defer { server.stop() }
        let authorizer = RouteFeedbackAuthorizer(url: server.url)
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: authorizer, validator: ProgressiveValidator(), redirectEvaluator: PreparedRouteEvaluator(current: true),
            streamsWholeResponses: true)
        let first = ProgressiveCapture(), second = ProgressiveCapture()
        let operation = load(resource, first); defer { operation.cancel() }
        try #require(await waitFor { first.byteCount > 0 })
        server.cut()
        try #require(await waitFor { authorizer.reported != nil })
        let following = load(resource, second); defer { following.cancel() }
        try await Task.sleep(for: .milliseconds(50))
        #expect(second.byteCount == 0 && second.terminalCount == 0,
            "A failed transfer is retired while route selection settles, before engine notification")
        authorizer.releaseFeedback()
        try #require(await waitFor { first.terminalCount == 1 && second.terminalCount == 1 })
        #expect(!first.loaded && !second.loaded && second.byteCount == 0)
        #expect(server.requestCount == 1)
    }

    @Test
    func routeFeedbackCannotAuthorizeAnotherRequestBeforeTheEngineReceivesItsFailure() async throws {
        let server = try ChunkedMediaServer(ending: .midChunk); defer { server.stop() }
        let authorizer = RouteFeedbackAuthorizer(url: server.url("/rest/stream.view"))
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: authorizer, validator: ProgressiveValidator(), redirectEvaluator: PreparedRouteEvaluator(current: true))
        let first = ProgressiveCapture(), second = ProgressiveCapture()
        let operation = resource.load(.init(range: .init(start: 0, endInclusive: 131_071), requiresAudioSignature: true)) { first.finish($0) }
        defer { operation.cancel() }
        try #require(await waitFor { authorizer.reported != nil })
        #expect(first.terminalCount == 0, "The route selector deliberately holds feedback before the engine's failure")
        let following = resource.load(.init(range: .init(start: 65_536, endInclusive: 131_071), requiresAudioSignature: false)) { second.finish($0) }
        defer { following.cancel() }
        try #require(await waitFor { second.terminalCount == 1 })
        #expect(server.requestCount == 1, "Retirement must precede a selector's route mutation")
        authorizer.releaseFeedback()
        try #require(await waitFor { first.terminalCount == 1 })
        #expect(!first.loaded && !second.loaded)
    }

    @Test
    func cancellationRetiresItsSubscriberBeforeTheLateSuffix() async throws {
        let server = try HeldExactMediaServer(); defer { server.stop() }
        let resource = makeResource(server), capture = ProgressiveCapture()
        let operation = load(resource, capture)
        try #require(await waitFor { capture.byteCount > 0 })
        operation.cancel()
        try #require(await waitFor { capture.terminalCount == 1 })
        let delivered = capture.byteCount
        server.finish()
        try await Task.sleep(for: .milliseconds(50))
        #expect(capture.byteCount == delivered && capture.terminalCount == 1)
        #expect(!capture.loaded)
    }

    @Test
    func invalidPrefixDispatchesNoBytesAndStopsTheStream() async throws {
        let server = try HeldExactMediaServer(body: Data(repeating: 0, count: 131_072)); defer { server.stop() }
        let resource = makeResource(server), capture = ProgressiveCapture()
        let operation = load(resource, capture); defer { operation.cancel() }
        try #require(await waitFor { capture.terminalCount == 1 })
        server.finish()
        #expect(capture.byteCount == 0 && !capture.loaded)
        #expect(server.requestCount == 1)
    }

    @Test
    func unknownLengthWaitsForCleanEOFWithoutInventingATotal() async throws {
        let server = try HeldExactMediaServer(declaresLength: false); defer { server.stop() }
        let resource = makeResource(server), capture = ProgressiveCapture()
        let operation = load(resource, capture); defer { operation.cancel() }
        try #require(await waitFor { server.prefixSent })
        try await Task.sleep(for: .milliseconds(50))
        #expect(capture.byteCount == 0 && capture.terminalCount == 0)
        server.finish()
        try #require(await waitFor { capture.terminalCount == 1 })
        #expect(capture.loaded && capture.byteCount == HeldExactMediaServer.body.count)
    }

    @Test
    func revokedCapturedGenerationCannotDeliverItsSuffixOrStartAnotherRequest() async throws {
        let server = try HeldExactMediaServer(); defer { server.stop() }
        let evaluator = PreparedRouteEvaluator(current: true)
        let resource = makeResource(server, evaluator: evaluator), capture = ProgressiveCapture()
        let operation = load(resource, capture); defer { operation.cancel() }
        try #require(await waitFor { capture.byteCount > 0 })
        let delivered = capture.byteCount
        evaluator.setCurrent(false)
        server.finish()
        try #require(await waitFor { capture.terminalCount == 1 })
        #expect(!capture.loaded && capture.byteCount == delivered)
        let retry = ProgressiveCapture(); let second = load(resource, retry); defer { second.cancel() }
        try #require(await waitFor { retry.terminalCount == 1 })
        #expect(retry.byteCount == 0 && server.requestCount == 1)
    }

    @Test
    func cacheWrapperForwardsLiveBytesButNeverObservesATruncatedWindowAsComplete() async throws {
        let server = try HeldExactMediaServer(); defer { server.stop() }
        let observed = ChunkedMediaObservations(), capture = ProgressiveCapture()
        let resource = DulcetCachingPlaybackResource(source: makeResource(server)) { _, data, _ in observed.record(data) }
        let operation = resource.loadProgressively(.init(range: .init(start: 0, endInclusive: 131_071),
            requiresAudioSignature: true), receive: { data, _ in capture.receive(data) }, completion: { capture.finish($0) })
        defer { operation.cancel() }
        try #require(await waitFor { capture.byteCount > 0 })
        #expect(observed.bytes.isEmpty)
        server.cut()
        try #require(await waitFor { capture.terminalCount == 1 })
        #expect(observed.bytes.isEmpty && !capture.loaded)
    }

    @Test @MainActor
    func nativeDecoderProgressesWhileTheRealResponseIsOpenThenObservesItsCut() async throws {
        let body = try Self.nativeMP3Body()
        let server = try HeldExactMediaServer(body: body, prefixCount: 524_288); defer { server.stop() }
        let capture = ProgressiveCapture(), trace = LoaderRetirementTrace()
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ProgressiveAuthorizer(url: server.url), validator: ProgressiveValidator(),
            redirectEvaluator: ProgressiveRedirectEvaluator(), sessionConfiguration: .ephemeral, streamsWholeResponses: true)
        let delegate = DulcetAVAssetResourceLoaderDelegate(resource: resource,
            attemptID: .init("progressive-native"), expectedContainer: .mp3,
            traceHandler: { trace.record($0) }, failureHandler: { _, failure, reason in capture.finish(.failed(error: failure, refreshReason: reason)) })
        let asset = AVURLAsset(url: URL(string: "dulcet-stream://progressive/track.mp3")!)
        let queue = DispatchQueue(label: "dulcet.tests.progressive-native-loader")
        asset.resourceLoader.setDelegate(delegate, queue: queue)
        let player = AVPlayer(playerItem: AVPlayerItem(asset: asset)); player.isMuted = true
        player.automaticallyWaitsToMinimizeStalling = false
        defer { player.pause(); player.replaceCurrentItem(with: nil); asset.cancelLoading(); asset.resourceLoader.setDelegate(nil, queue: nil) }
        player.play()
        var progressed = false
        for _ in 0..<500 {
            if player.currentTime().seconds > 0.15 { progressed = true; break }
            try await Task.sleep(for: .milliseconds(10))
        }
        print("DULCET progressive-native status=\(player.currentItem?.status.rawValue ?? -1) wait=\(player.reasonForWaitingToPlay?.rawValue ?? "none") error=\(player.currentItem?.error?.localizedDescription ?? "none") trace=\(trace.diagnostic)")
        try #require(server.prefixSent)
        #expect(progressed, "The actual AVPlayer decoder must advance while the socket still withholds its suffix")
        #expect(server.requestCount == 1)
        server.cut()
        let cutObserved = await waitFor { capture.terminalCount > 0 }
        print("DULCET progressive-native-cut status=\(player.currentItem?.status.rawValue ?? -1) trace=\(trace.diagnostic)")
        try #require(cutObserved)
        #expect(!capture.loaded)
        #expect(server.requestCount == 1)
        withExtendedLifetime(delegate) {}
    }

    @Test @MainActor
    func nativeFullMP3PositiveControlReallyDecodes() async throws {
        let server = try HeldExactMediaServer(body: try Self.nativeMP3Body(), prefixCount: 524_288); defer { server.stop() }
        let trace = LoaderRetirementTrace()
        let resource = DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ProgressiveAuthorizer(url: server.url), validator: ProgressiveValidator(),
            redirectEvaluator: ProgressiveRedirectEvaluator(), streamsWholeResponses: true)
        let delegate = DulcetAVAssetResourceLoaderDelegate(resource: resource, attemptID: .init("progressive-control"),
            expectedContainer: .mp3, traceHandler: { trace.record($0) }, failureHandler: { _, _, _ in trace.recordFailure() })
        let asset = AVURLAsset(url: URL(string: "dulcet-stream://progressive/control.mp3")!)
        asset.resourceLoader.setDelegate(delegate, queue: DispatchQueue(label: "dulcet.tests.progressive-control"))
        let player = AVPlayer(playerItem: AVPlayerItem(asset: asset)); player.isMuted = true
        player.automaticallyWaitsToMinimizeStalling = false
        defer { player.pause(); player.replaceCurrentItem(with: nil); asset.cancelLoading(); asset.resourceLoader.setDelegate(nil, queue: nil) }
        player.play()
        try #require(await waitFor { server.prefixSent })
        server.finish()
        var progressed = false
        for _ in 0..<500 {
            if player.currentTime().seconds > 0.15 { progressed = true; break }
            try await Task.sleep(for: .milliseconds(10))
        }
        print("DULCET progressive-control status=\(player.currentItem?.status.rawValue ?? -1) wait=\(player.reasonForWaitingToPlay?.rawValue ?? "none") error=\(player.currentItem?.error?.localizedDescription ?? "none") trace=\(trace.diagnostic)")
        #expect(progressed, "Positive control: the exact same complete MP3 must decode through this loader")
        #expect(trace.failureCount == 0)
        withExtendedLifetime(delegate) {}
    }

    private static func nativeMP3Body() throws -> Data {
        #if SWIFT_PACKAGE
        let fixture = Bundle.module.url(forResource: "navidrome-reference", withExtension: "mp3", subdirectory: "Fixtures")
        #else
        // Native Xcode test targets copy this resource into the test bundle's root.
        let fixture = Bundle(for: ProgressiveFixtureBundleToken.self).url(forResource: "navidrome-reference", withExtension: "mp3")
        #endif
        return try Data(contentsOf: #require(fixture))
    }

    private func makeResource(_ server: HeldExactMediaServer,
        evaluator: any DulcetPlaybackRedirectEvaluating = ProgressiveRedirectEvaluator()) -> DulcetURLSessionPlaybackResource {
        DulcetURLSessionPlaybackResource(expectedContainer: .mp3,
            authorizer: ProgressiveAuthorizer(url: server.url), validator: ProgressiveValidator(),
            redirectEvaluator: evaluator, sessionConfiguration: .ephemeral, streamsWholeResponses: true)
    }
    private func load(_ resource: DulcetURLSessionPlaybackResource, _ capture: ProgressiveCapture) -> any DulcetPlaybackResourceLoadOperation {
        resource.loadProgressively(.init(range: .init(start: 0, endInclusive: Int64(HeldExactMediaServer.body.count - 1)),
            requiresAudioSignature: true), receive: { data, _ in capture.receive(data) }, completion: { capture.finish($0) })
    }

    private func waitFor(_ predicate: @escaping @Sendable () -> Bool) async -> Bool {
        for _ in 0..<200 {
            if predicate() { return true }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return predicate()
    }
}

private final class ProgressiveCapture: @unchecked Sendable {
    private let lock = NSLock()
    private var bytes = 0
    private var terminals = 0
    private var succeeded = false
    var byteCount: Int { lock.lock(); defer { lock.unlock() }; return bytes }
    var terminalCount: Int { lock.lock(); defer { lock.unlock() }; return terminals }
    var loaded: Bool { lock.lock(); defer { lock.unlock() }; return succeeded }
    func receive(_ data: Data) { lock.lock(); bytes += data.count; lock.unlock() }
    func finish(_ outcome: DulcetPlaybackResourceLoadOutcome) {
        lock.lock(); terminals += 1; if case .loaded = outcome { succeeded = true }; lock.unlock()
    }
}

private final class ProgressiveOperation: DulcetPlaybackResourceLoadOperation, @unchecked Sendable {
    func cancel() {}
}
private final class ProgressiveAuthorizer: DulcetPlaybackRequestAuthorizing, @unchecked Sendable {
    let url: URL
    init(url: URL) { self.url = url }
    func authorize(range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        var request = URLRequest(url: url); request.timeoutInterval = 10
        request.setValue("bytes=\(range.start)-\(range.endInclusive)", forHTTPHeaderField: "Range")
        completion(.success(.init(request: request, routeBaseURL: "https://media.example.invalid/music", routeGeneration: 19)))
        return ProgressiveOperation()
    }
}
private final class ProgressiveValidator: DulcetPlaybackResponsePrefixValidating, @unchecked Sendable {
    private let signature: Data
    init(signature: Data = Data("ID3".utf8)) { self.signature = signature }
    func validatePrefix(response: DulcetPlaybackHTTPResponse) -> DulcetPlaybackResponseValidation {
        guard response.statusCode == 200, response.body.starts(with: signature),
              let length = response.contentLength, length > 0 else { return .rejected(error: .protocolViolation, refreshReason: nil) }
        return .accepted(contentInformation: .init(contentLength: length, supportsByteRanges: false))
    }
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        guard response.statusCode == 200, response.body.starts(with: signature),
              response.contentLength == nil || Int64(response.body.count) == response.contentLength else { return .rejected(error: .protocolViolation, refreshReason: nil) }
        return .accepted(contentInformation: .init(contentLength: Int64(response.body.count), supportsByteRanges: false))
    }
}
private final class ProgressiveRedirectEvaluator: DulcetPlaybackRedirectEvaluating, @unchecked Sendable {
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision { .reject(.transport) }
}

private final class HeldExactMediaServer: @unchecked Sendable {
    static let body = Data("ID3".utf8) + Data(repeating: 0, count: 131_069)
    private let listener: NWListener
    private let queue = DispatchQueue(label: "dulcet.tests.held-exact-media")
    private let lock = NSLock()
    private var connection: NWConnection?
    private var sentPrefix = false
    private var finishingRequested = false
    private var readyConnections: [NWConnection] = []
    private var finishedConnections: Set<ObjectIdentifier> = []
    private var requests = 0
    var prefixSent: Bool { lock.lock(); defer { lock.unlock() }; return sentPrefix }
    var requestCount: Int { lock.lock(); defer { lock.unlock() }; return requests }
    var url: URL { URL(string: "http://127.0.0.1:\(listener.port!.rawValue)/rest/stream")! }
    private let responseBody: Data
    private let declaresLength: Bool
    private let prefixCount: Int
    init(body: Data = HeldExactMediaServer.body, declaresLength: Bool = true, prefixCount: Int = 65_536) throws {
        responseBody = body; self.declaresLength = declaresLength; self.prefixCount = prefixCount
        listener = try NWListener(using: .tcp, on: .any)
        let ready = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { state in if case .ready = state { ready.signal() } }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { connection.cancel(); return }
            lock.lock(); self.connection = connection; lock.unlock()
            connection.start(queue: queue)
            receiveHeaders(connection, accumulated: Data())
        }
        listener.start(queue: queue)
        guard ready.wait(timeout: .now() + 5) == .success else { listener.cancel(); throw CocoaError(.fileReadUnknown) }
    }
    private func receiveHeaders(_ connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8_192) { [weak self] data, _, _, error in
            guard let self, error == nil, let data else { connection.cancel(); return }
            let request = accumulated + data
            guard request.range(of: Data("\r\n\r\n".utf8)) != nil else { receiveHeaders(connection, accumulated: request); return }
            lock.lock(); requests += 1; lock.unlock()
            let length = declaresLength ? "Content-Length: \(responseBody.count)\r\n" : ""
            let header = Data("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\n\(length)Connection: close\r\n\r\n".utf8)
            connection.send(content: header + responseBody.prefix(prefixCount), completion: .contentProcessed { [weak self] error in
                guard let self, error == nil else { return }
                lock.lock()
                sentPrefix = true; readyConnections.append(connection)
                let shouldFinish = finishingRequested
                lock.unlock()
                if shouldFinish { finish(connection) }
            })
        }
    }
    func finish() {
        lock.lock(); finishingRequested = true; let ready = readyConnections; lock.unlock()
        for connection in ready { finish(connection) }
    }
    private func finish(_ connection: NWConnection) {
        lock.lock(); let first = finishedConnections.insert(ObjectIdentifier(connection)).inserted; lock.unlock()
        guard first else { return }
        connection.send(content: responseBody.dropFirst(prefixCount), contentContext: .finalMessage, isComplete: true,
            completion: .contentProcessed { _ in connection.cancel() })
    }
    func cut() { lock.lock(); let current = connection; lock.unlock(); current?.cancel() }
    func stop() { cut(); listener.cancel() }
}

private final class ProgressiveFixtureBundleToken: NSObject {}

extension PlaybackResourceLoadingTests {
    @Test
    func automaticMP3RequiresStableExactRangeIdentity() async {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
        for tag in ["\"v1\"", "W/\"v1\"", "", "invalid"] {
            let log = ScriptedRequestLog()
            ScriptedPlaybackURLProtocol.install { request in
                let number = log.record(request)
                #expect(request.value(forHTTPHeaderField: "Purpose") == (number == 1 ? "prefetch" : nil))
                if number > 1 {
                    #expect(request.value(forHTTPHeaderField: "If-Range") == "\"v1\"")
                }
                return .response(status: 206, headers: [
                    "Content-Type": "audio/mpeg", "Content-Range": "bytes 0-2/960", "Content-Length": "3",
                    "ETag": number == 1 ? tag : "\"v2\"", "Accept-Ranges": "bytes"
                ], body: Data("ID3".utf8))
            }
            let resource = DulcetURLSessionPlaybackResource(
                expectedContainer: .mp3, authorizer: FixedPlaybackAuthorizer(url: URL(string: "https://source.invalid/stream")!),
                validator: TotalLengthValidator(expected: 960, container: .mp3), redirectEvaluator: CredentialStrippingRedirectEvaluator(),
                sessionConfiguration: configuration, streamsWholeResponses: true, automaticMP3: true, isPrefetch: true)
            let first = await load(resource)
            if tag == "\"v1\"" {
                guard case let .loaded(_, info) = first else { Issue.record("Missing first bytes"); continue }
                #expect(info.supportsByteRanges)
                resource.promoteFromPrefetch()
                guard case .failed(.undecodable, _) = await load(resource) else {
                    Issue.record("Changed ETag must not reach the decoder"); continue
                }
            } else if case .failed(.undecodable, _) = first {
                continue
            } else {
                Issue.record("Automatic must reject missing range proof")
            }
        }
    }
}

private extension PlaybackTransfer {
    mutating func measure(_ bytes: Int, now: TimeInterval) -> Double? {
        measure(bytes, now: .init(uptime: now, wall: now))
    }
}

extension PlaybackResourceLoadingTests {
    @Test(arguments: [60.0, 100.0])
    func steadySlowPayloadStillMeasures(kbps: Double) {
        var transfer = PlaybackTransfer(completion: { _, _, _, _ in }, cancellation: {}, receive: nil)
        #expect(transfer.measure(1024, now: 0) == nil)
        var result: Double?
        for packet in 1...31 {
            result = transfer.measure(1024, now: Double(packet) * 8.192 / kbps)
        }
        #expect(abs((result ?? 0) - kbps) < 0.01)
    }

    @Test
    func prefetchAndSuspendedWindowsNeverReportSpeed() {
        var transfer = PlaybackTransfer(completion: { _, _, _, _ in }, cancellation: {}, receive: nil)
        #expect(transfer.measure(1024, now: 1) == nil)
        #expect(transfer.measure(31 * 1024, now: .init(uptime: 1.1, wall: 32)) == nil)
        transfer.measuresSpeed = false
        #expect(transfer.measure(32 * 1024, now: 32.1) == nil)
        #expect(transfer.measure(32 * 1024, now: 32.2) == nil)
    }

    @Test
    func payloadRateStartsInsideTheFirstReadAndIgnoresCoalescedBursts() {
        var transfer = PlaybackTransfer(completion: { _, _, _, _ in }, cancellation: {}, receive: nil)
        #expect(transfer.measure(1024, now: 5) == nil)
        #expect(transfer.measure(30 * 1024, now: 5.3) == nil)
        #expect(transfer.measure(1024, now: 5.5) == 507.904)
        #expect(transfer.measure(32 * 1024, now: 6) == 524.288)
        var burst = PlaybackTransfer(completion: { _, _, _, _ in }, cancellation: {}, receive: nil)
        #expect(burst.measure(64 * 1024, now: 1) == nil)
        #expect(burst.measure(16 * 1024, now: 1) == nil)
    }

    @Test
    func automaticMP3BoundsOpeningAndSeekWindows() {
        func range(_ start: Int64, _ end: Int64) -> DulcetPlaybackByteRange {
            DulcetURLSessionPlaybackResource.boundedMP3Request(
                .init(range: .init(start: start, endInclusive: end), requiresAudioSignature: start == 0)
            ).range
        }
        #expect(range(0, 262_143) == .init(start: 0, endInclusive: 32_767))
        #expect(range(262_144, 1_310_719) == .init(start: 262_144, endInclusive: 327_679))
        #expect(range(1_000, 1_010) == .init(start: 1_000, endInclusive: 1_010))
    }

    @Test
    func automaticMP3OpeningCorrectionCancelsTransportWithoutFailure() async {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
        let capture = ResourceRetirementCapture()
        let holder = PlaybackOperationHolder()
        let resource = makeURLSessionResource(validator: AcceptingPlaybackValidator(),
            configuration: configuration, transportRetry: .playback)
        await withCheckedContinuation { (started: CheckedContinuation<Void, Never>) in
            ScriptedPlaybackURLProtocol.install { _ in .held { started.resume() } }
            holder.operation = resource.load(.init(range: .init(start: 0, endInclusive: 262_143),
                requiresAudioSignature: true)) { capture.record($0) }
        }
        resource.cancelPlayback()
        for _ in 0..<100 {
            if capture.count > 0 { break }
            try? await Task.sleep(for: .milliseconds(10))
        }
        #expect(capture.count == 1)
        #expect(capture.cancelled)
        guard case .cancelled = await load(resource) else {
            Issue.record("A retired asset must not restart its original read")
            return
        }
    }
}

extension PlaybackResourceLoadingTests {
    @Test
    func automaticMP3ReusesTheHeaderAndChecksEachSeekThroughTheCacheWrapper() async {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedPlaybackURLProtocol.self]
        let log = ScriptedRequestLog()
        ScriptedPlaybackURLProtocol.install { request in
            let call = log.record(request)
            if call == 1 || call == 3 {
                return .response(status: 429, headers: ["Retry-After": "1"], body: Data("busy".utf8))
            }
            let index = call / 2
            let lower = index == 1 ? 0 : 450_000
            let length = index == 1 ? 32_768 : 65_536
            if index > 1 { #expect(request.value(forHTTPHeaderField: "If-Range") == "\"same\"") }
            return .response(status: 206, headers: [
                "Content-Type": "audio/mpeg", "Content-Length": String(length), "ETag": "\"same\"",
                "Content-Range": "bytes \(lower)-\(lower + length - 1)/900000"
            ], body: Data(repeating: 31, count: length))
        }
        let resource = DulcetURLSessionPlaybackResource(
            expectedContainer: .mp3, authorizer: FixedPlaybackAuthorizer(url: URL(string: "https://source.invalid/stream")!),
            validator: AutomaticRangeValidator(), redirectEvaluator: CredentialStrippingRedirectEvaluator(),
            sessionConfiguration: configuration, streamsWholeResponses: true, automaticMP3: true, transportRetry: .playback)
        let started = ContinuousClock.now
        let wrapped = DulcetCachingPlaybackResource(source: resource, observe: { _, _, _ in })
        for (start, end, expected) in [(0, 1, 2), (0, 262_143, 32_768), (450_000, 899_999, 65_536)] {
            let holder = PlaybackOperationHolder()
            let capture = ProgressiveCapture()
            let outcome: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { continuation in
                holder.operation = wrapped.loadProgressively(.init(
                    range: .init(start: Int64(start), endInclusive: Int64(end)), requiresAudioSignature: start == 0
                ), receive: { data, _ in capture.receive(data) }, completion: { outcome in
                    withExtendedLifetime(holder) { continuation.resume(returning: outcome) }
                })
            }
            guard case let .loaded(_, info) = outcome else { Issue.record("Range failed"); return }
            #expect(capture.byteCount == expected)
            #expect(info.supportsByteRanges)
            #expect(info.contentLength == 900_000)
        }
        #expect(log.observed == ["bytes=0-32767", "bytes=0-32767", "bytes=450000-515535", "bytes=450000-515535"])
        #expect(started.duration(to: .now) >= .seconds(2))
    }
}

private final class AutomaticRangeValidator: DulcetPlaybackResponsePrefixValidating {
    func validatePrefix(response: DulcetPlaybackHTTPResponse) -> DulcetPlaybackResponseValidation {
        .rejected(error: .protocolViolation, refreshReason: nil)
    }
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
                  requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        #expect(response.statusCode == 206)
        #expect(response.contentLength == 900_000)
        #expect(response.body.count == requestedRange.length)
        #expect(requiresAudioSignature == (requestedRange.start == 0))
        return .accepted(contentInformation: .init(contentLength: 900_000, supportsByteRanges: true, container: .mp3))
    }
}

// MARK: The opening bytes. AVFoundation asks an original file for two bytes and then again from zero.

extension PlaybackResourceLoadingTests {
    @Test(arguments: [false, true])
    func theOpeningBytesOfAnOriginalFileAreReadOnce(whileRunning: Bool) async {
        let server = OpeningServer()
        let resource = server.resource()
        let first = OpeningQuestion(resource)
        await server.receives(1)
        if !whileRunning { server.answer(0) }
        if !whileRunning { #expect(await first.end == .loaded(OpeningServer.bytes)) }
        let second = OpeningQuestion(resource)
        if whileRunning { server.answer(0) }
        #expect(await first.end == .loaded(OpeningServer.bytes))
        #expect(await second.end == .loaded(OpeningServer.bytes))
        #expect(server.requests.count == 1)
    }

    /// A server that ignores the range sends the whole file, which may be as large as it likes.
    @Test
    func aWholeFileInAnswerToTheOpeningRangeIsNotKept() async {
        let server = OpeningServer()
        let resource = server.resource()
        let whole = OpeningServer.bytes + Data([0])
        for number in 0..<2 {
            let question = OpeningQuestion(resource)
            await server.receives(number + 1)
            server.answer(number, status: 200, whole)
            #expect(await question.end == .loaded(whole))
        }
    }

    @Test
    func oneQuestionGivenUpLeavesTheOtherItsAnswer() async {
        let server = OpeningServer()
        let resource = server.resource()
        let first = OpeningQuestion(resource), second = OpeningQuestion(resource)
        await server.receives(1)
        first.cancel()
        #expect(await first.end == .cancelled(0))
        server.answer(0)
        #expect(await second.end == .loaded(OpeningServer.bytes))
        #expect(await first.end == .cancelled(0))
        #expect(server.requests.count == 1)
    }

    @Test
    func theLastQuestionGivenUpStopsTheReadAndTheNextStartsAnother() async {
        let server = OpeningServer()
        let resource = server.resource()
        let first = OpeningQuestion(resource), second = OpeningQuestion(resource)
        await server.receives(1)
        first.cancel(); second.cancel()
        #expect(await first.end == .cancelled(0))
        #expect(await second.end == .cancelled(0))
        await until("the read went on") { server.requests[0].stopped }
        let third = OpeningQuestion(resource)
        await server.receives(2)
        server.answer(1)
        #expect(await third.end == .loaded(OpeningServer.bytes))
        resource.cancelPlayback()
        #expect(await OpeningQuestion(resource).end == .cancelled(0), "a song that was given up hands out nothing it kept")
        #expect(server.requests.count == 2)
    }

    @Test
    func refusedOpeningBytesReachNobody() async {
        let server = OpeningServer()
        let resource = server.resource()
        let first = OpeningQuestion(resource), second = OpeningQuestion(resource)
        await server.receives(1)
        server.answer(0, Data("text".utf8))
        #expect(await first.end == .failed(.undecodable, 0))
        #expect(await second.end == .failed(.undecodable, 0))
        #expect(await OpeningQuestion(resource).end == .failed(.undecodable, 0))
        #expect(server.requests.count == 1)
    }

    @Test
    func aBusyServerIsAskedOnceMoreForEveryoneWhoWaits() async {
        let server = OpeningServer()
        let resource = server.resource()
        let first = OpeningQuestion(resource), second = OpeningQuestion(resource)
        await server.receives(1)
        server.answer(0, status: 429, Data())
        await server.receives(2)
        server.answer(1)
        #expect(await first.end == .loaded(OpeningServer.bytes))
        #expect(await second.end == .loaded(OpeningServer.bytes))
        #expect(server.requests.count == 2)
    }

    @Test
    func keptOpeningBytesDoNotOutliveTheirRoute() async {
        let server = OpeningServer(), routes = OpeningRoutes()
        let resource = server.resource(routes: routes)
        let first = OpeningQuestion(resource)
        await server.receives(1)
        server.answer(0)
        #expect(await first.end == .loaded(OpeningServer.bytes))
        routes.replace()
        let second = OpeningQuestion(resource)
        await server.receives(2)
        server.answer(1)
        #expect(await second.end == .loaded(OpeningServer.bytes))
        #expect(await OpeningQuestion(resource).end == .loaded(OpeningServer.bytes))
        #expect(server.requests.count == 2)
    }

    @Test
    func openingBytesWhoseRouteWentOnTheWayReachNobody() async {
        let server = OpeningServer(), routes = OpeningRoutes()
        let resource = server.resource(routes: routes)
        let first = OpeningQuestion(resource), second = OpeningQuestion(resource)
        await server.receives(1)
        routes.replace()
        server.answer(0)
        #expect(await first.end == .failed(.transport, 0))
        #expect(await second.end == .failed(.transport, 0))
        let third = OpeningQuestion(resource)
        await server.receives(2)
        server.answer(1)
        #expect(await third.end == .loaded(OpeningServer.bytes))
    }

    enum BetweenTwoAnswers: CaseIterable { case routeGoes, otherIsGivenUp, songIsGivenUp }

    /// Whoever gets the bytes first may see the route go, or give up the other question or the song.
    @Test(arguments: BetweenTwoAnswers.allCases)
    func everyHandOutOfTheOpeningBytesIsDecidedByItself(event: BetweenTwoAnswers) async {
        let server = OpeningServer(), routes = OpeningRoutes()
        let resource = server.resource(routes: routes)
        let second = OSAllocatedUnfairLock<OpeningQuestion?>(initialState: nil)
        let first = OpeningQuestion(resource) {
            switch event {
            case .routeGoes: routes.replace()
            case .otherIsGivenUp: second.withLock { $0 }?.cancel()
            case .songIsGivenUp: resource.cancelPlayback()
            }
        }
        await server.receives(1)
        let other = OpeningQuestion(resource)
        second.withLock { $0 = other }
        server.answer(0)
        #expect(await first.end == .loaded(OpeningServer.bytes))
        #expect(await other.end == (event == .routeGoes ? .failed(.transport, 0) : .cancelled(0)))
        #expect(server.requests.count == 1)
    }

    /// A later piece is refused for good: the bytes kept from the opening are not handed out either.
    @Test
    func keptOpeningBytesDoNotOutliveTheirSong() async {
        let server = OpeningServer()
        let resource = server.resource()
        let first = OpeningQuestion(resource)
        await server.receives(1)
        server.answer(0)
        #expect(await first.end == .loaded(OpeningServer.bytes))
        let later = OpeningQuestion(resource, range: OpeningServer.later)
        await server.receives(2)
        server.answer(1, status: 401)
        #expect(await later.end == .failed(.authentication, 0))
        #expect(await OpeningQuestion(resource).end == .failed(.authentication, 0))
        #expect(server.requests.count == 2)
    }

    /// Only a song that gave the player something rides out a lost connection.
    @Test(arguments: [false, true])
    func openingBytesCountAsDeliveredOnlyWhenSomeoneGotThem(someoneDid: Bool) async {
        let server = OpeningServer(), routes = OpeningRoutes()
        let resource = server.resource(routes: routes)
        let first = OpeningQuestion(resource)
        await server.receives(1)
        if !someoneDid { routes.replace() }
        server.answer(0)
        #expect(await first.end == (someoneDid ? .loaded(OpeningServer.bytes) : .failed(.transport, 0)))
        let next = OpeningQuestion(resource, range: someoneDid ? OpeningServer.later : OpeningServer.range)
        await server.receives(2)
        server.loseConnection(1)
        if someoneDid {
            await server.receives(3)
            server.answer(2)
            #expect(await next.end == .loaded(OpeningServer.bytes))
        } else {
            #expect(await next.end == .failed(.transport, 0))
            #expect(server.requests.count == 2)
        }
    }

    /// The answer of a read that was given up is refused while its replacement already runs.
    @Test
    func aRefusalForAReadThatWasGivenUpLeavesTheNextOneAlone() async {
        let server = OpeningServer(), validator = OpeningValidator()
        let resource = server.resource(validator: validator)
        let first = OpeningQuestion(resource)
        await server.receives(1)
        validator.hold.close()
        server.answer(0, status: 401)
        await until("the refusal was not looked at") { validator.hold.isWaiting }
        first.cancel()
        #expect(await first.end == .cancelled(0))
        let second = OpeningQuestion(resource)
        await server.receives(2)
        validator.hold.open()
        server.answer(1)
        #expect(await second.end == .loaded(OpeningServer.bytes))
        #expect(await OpeningQuestion(resource).end == .loaded(OpeningServer.bytes))
        #expect(server.requests.count == 2)
    }

    /// The network changes between the first attempt's authorization and its request. That attempt
    /// goes on a little, but the bytes come from the second one and are judged by its route.
    @Test
    func theOpeningBytesAreJudgedByTheRouteOfTheAttemptTheyCameFrom() async {
        let server = OpeningServer(), routes = OpeningRoutes()
        let resource = server.resource(routes: routes)
        routes.hold.close()
        let first = OpeningQuestion(resource)
        await until("the first attempt was not authorized") { routes.hold.isWaiting }
        routes.replace()
        resource.wakeTransportRetries(topologyChanged: true)
        await server.receives(1)
        #expect(server.requests[0].generation == "2")
        routes.hold.open()
        await until("the first attempt did not go on") { routes.dispatched == 2 }
        server.answer(0)
        #expect(await first.end == .loaded(OpeningServer.bytes))
        #expect(await OpeningQuestion(resource).end == .loaded(OpeningServer.bytes))
        #expect(server.requests.count == 1)
    }
}

// MARK: What the next song's preparation read. A skip starts that song with a resource of its own.

extension PlaybackResourceLoadingTests {
    private static let further = Data("-further".utf8), behind = Data("-behind-".utf8)

    /// Prepares the next song, its opening and the piece after it, and hands over what is kept of it.
    private func prepared(_ server: OpeningServer, routes: OpeningRoutes = OpeningRoutes(), tag: String? = "\"v1\"",
                          file length: Int = 960) async -> DulcetPlaybackKeptBytes? {
        let held = DulcetPlaybackHeldBytes()
        let resource = server.resource(routes: routes, isPrefetch: true, heldBytes: held)
        let opening = OpeningQuestion(resource)
        await server.receives(1)
        server.answer(0, ofFile: length, tag: tag)
        #expect(await opening.end == .loaded(OpeningServer.bytes))
        let later = OpeningQuestion(resource, range: OpeningServer.later)
        await server.receives(2)
        server.answer(1, Self.further, ofFile: length, tag: tag)
        #expect(await later.end == .loaded(Self.further))
        return held.take()
    }

    /// The first answer behind the kept bytes shows that the file is still the same. Its head is enough,
    /// and its bytes are not asked for a second time.
    @Test
    func aSkipGoesOnReadingWhereThePreparationStopped() async throws {
        let server = OpeningServer(), kept = try #require(await prepared(server))
        let resource = server.resource(keptBytes: kept)
        let opening = OpeningQuestion(resource)
        await server.receives(3)
        #expect(server.requests[2].range == "bytes=16-959")
        try await Task.sleep(for: .milliseconds(50))
        #expect(!opening.hasEnded, "not before the server has named the file")
        server.answerHead(2, bytes: 8)
        #expect(await opening.end == .loaded(OpeningServer.bytes))
        #expect(await OpeningQuestion(resource, range: .init(start: 4, endInclusive: 9)).end == .loaded(Data("open-f".utf8)))
        let next = OpeningQuestion(resource, range: .init(start: 16, endInclusive: 23))
        server.answerBody(2, Self.behind)
        #expect(await next.end == .loaded(Self.behind))
        #expect(server.requests.count == 3)
    }

    enum NoProof: CaseIterable { case anotherFile, anotherLength, noTag, weakTag, wholeFile, anotherRange, routeIsGone }

    /// Whatever keeps the server from naming the same file: not one kept byte is played, and the song is
    /// asked for from the top.
    @Test(arguments: NoProof.allCases)
    func keptBytesOfAFileThatMayBeAnotherAreDropped(reason: NoProof) async throws {
        let server = OpeningServer(), routes = OpeningRoutes(), kept = try #require(await prepared(server, routes: routes))
        let resource = server.resource(routes: routes, keptBytes: kept)
        let opening = OpeningQuestion(resource)
        await server.receives(3)
        switch reason {
        case .anotherFile: server.answer(2, Self.behind, tag: "\"v2\"")
        case .anotherLength: server.answer(2, Self.behind, ofFile: 961)
        case .noTag: server.answer(2, Self.behind, tag: nil)
        case .weakTag: server.answer(2, Self.behind, tag: "W/\"v1\"")
        case .wholeFile: server.answer(2, status: 200, Self.behind)
        case .anotherRange: server.answer(2, Self.behind, range: "bytes 24-31/960")
        case .routeIsGone:
            routes.replace()
            server.answer(2, Self.behind)
        }
        await server.receives(4)
        #expect(server.requests[3].range == "bytes=0-7")
        let new = Data("ID3-NEW!".utf8)
        server.answer(3, new, tag: "\"v2\"")
        #expect(await opening.end == .loaded(new))
        let later = OpeningQuestion(resource, range: OpeningServer.later)
        await server.receives(5)
        server.answer(4, tag: "\"v2\"")
        #expect(await later.end == .loaded(OpeningServer.bytes))
    }

    @Test(arguments: [nil, "W/\"v1\""] as [String?])
    func nothingIsKeptOfAFileWithoutAStrongTag(tag: String?) async {
        #expect(await prepared(OpeningServer(), tag: tag) == nil)
    }

    /// Once kept bytes were heard, what comes after them has to be of the same file.
    @Test
    func aFileReplacedBehindTheKeptBytesEndsTheAttempt() async throws {
        let server = OpeningServer(), resource = server.resource(keptBytes: try #require(await prepared(server)))
        let opening = OpeningQuestion(resource)
        await server.receives(3)
        server.answer(2, Self.behind)
        #expect(await opening.end == .loaded(OpeningServer.bytes))
        let later = OpeningQuestion(resource, range: .init(start: 24, endInclusive: 31))
        await server.receives(4)
        server.answer(3, tag: "\"v2\"")
        #expect(await later.end == .failed(.protocolViolation, 0))
    }

    /// A song that is here to its end is asked about with one byte.
    @Test
    func aSongKeptWholeStillNeedsItsProof() async throws {
        let server = OpeningServer(), kept = try #require(await prepared(server, file: 16))
        let opening = OpeningQuestion(server.resource(keptBytes: kept))
        await server.receives(3)
        #expect(server.requests[2].range == "bytes=15-15")
        server.answer(2, Data("r".utf8), ofFile: 16)
        #expect(await opening.end == .loaded(OpeningServer.bytes))
    }

    @Test
    func aRefusedProofRefusesTheSong() async throws {
        let server = OpeningServer(), kept = try #require(await prepared(server))
        let opening = OpeningQuestion(server.resource(keptBytes: kept))
        await server.receives(3)
        server.answer(2, status: 401)
        #expect(await opening.end == .failed(.authentication, 0))
        #expect(server.requests.count == 3)
    }

    enum BadAnswer: CaseIterable { case wrongStart, tooLong, cutShort, errorInAGoodAnswer, refusal }

    /// What the check refuses is not kept.
    @Test(arguments: BadAnswer.allCases)
    func onlyAnAcceptedPieceIsKept(answer: BadAnswer) async {
        let server = OpeningServer(), held = DulcetPlaybackHeldBytes()
        let resource = server.resource(isPrefetch: true, heldBytes: held)
        let later = OpeningQuestion(resource, range: OpeningServer.later)
        await server.receives(1)
        switch answer {
        case .wrongStart: server.answer(0, range: "bytes 0-7/960")
        case .tooLong: server.answer(0, OpeningServer.bytes + Data([0]))
        case .cutShort: server.answer(0, Data(OpeningServer.bytes.dropLast()), range: "bytes 8-15/960")
        case .errorInAGoodAnswer: server.answer(0, Data("{\"subsonic-response\":{\"status\":\"failed\"}}".utf8), range: "bytes 8-15/960")
        case .refusal: server.answer(0, status: 401)
        }
        #expect(await later.end == .failed(answer == .refusal ? .authentication : .protocolViolation, 0))
        #expect(held.take() == nil)
    }

    /// The next song is given up while the check looks at its bytes: nothing of them is left behind.
    @Test
    func aPreparationThatWasGivenUpKeepsNothingMore() async {
        let server = OpeningServer(), held = DulcetPlaybackHeldBytes(), validator = OpeningValidator()
        let first = OpeningQuestion(server.resource(validator: validator, isPrefetch: true, heldBytes: held))
        await server.receives(1)
        validator.hold.close()
        server.answer(0)
        await until("the answer was not looked at") { validator.hold.isWaiting }
        first.cancel()
        validator.hold.open()
        #expect(await first.end == .cancelled(0))
        try? await Task.sleep(for: .milliseconds(50))
        #expect(held.take() == nil)
    }

    @Test
    func keptPiecesNeitherOverlapNorLeaveOutWhatIsNew() throws {
        let file = Data((0..<100).map { UInt8($0) })
        func kept(_ ranges: [Range<Int>]) -> DulcetPlaybackKeptBytes {
            ranges.reduce(DulcetPlaybackKeptBytes(version: .init(tag: "\"v1\"", length: 100),
                information: .init(contentLength: 100, supportsByteRanges: true))) {
                $0.adding(file[$1], from: Int64($1.lowerBound), admitted: { true })
            }
        }
        for order in [[0..<20, 10..<30], [10..<30, 0..<20], [0..<30, 5..<10], [5..<10, 0..<30]] {
            let bytes = kept(order)
            #expect(bytes.count == 30)
            guard case let .loaded(data, _) = try #require(bytes.read(.init(start: 0, endInclusive: 99))).outcome else { return }
            #expect(data == file.prefix(30))
        }
        let hole = kept([0..<10, 20..<60, 95..<100])
        #expect(hole.read(.init(start: 12, endInclusive: 30)) == nil)
        #expect(hole.gap(in: .init(start: 12, endInclusive: 30)) == .init(start: 12, endInclusive: 19))
        #expect(hole.end == 60, "how far the song itself was read, not its last bytes")
        #expect(hole.proofRange(from: 0) == .init(start: 60, endInclusive: 94))
    }

    /// No transfer starts while the audible song waits. The one under way goes on, and one that is
    /// given up while it waits is over at once.
    @Test
    func aHeldSongStartsNoTransfer() async throws {
        let server = OpeningServer(), resource = server.resource(isPrefetch: true)
        let opening = OpeningQuestion(resource)
        await server.receives(1)
        resource.holdTransfers(true)
        server.answer(0)
        #expect(await opening.end == .loaded(OpeningServer.bytes))
        #expect(await OpeningQuestion(resource).end == .loaded(OpeningServer.bytes), "what is here is handed out")
        let later = OpeningQuestion(resource, range: OpeningServer.later)
        let givenUp = OpeningQuestion(resource, range: .init(start: 16, endInclusive: 23))
        givenUp.cancel()
        #expect(await givenUp.end == .cancelled(0))
        try await Task.sleep(for: .milliseconds(100))
        #expect(server.requests.count == 1)
        resource.holdTransfers(false)
        await server.receives(2)
        #expect(server.requests[1].range == "bytes=8-15")
        resource.holdTransfers(true)
        server.loseConnection(1)
        // The first repetition is due after a moment, and waits as well.
        try await Task.sleep(for: .milliseconds(700))
        #expect(server.requests.count == 2)
        resource.holdTransfers(false)
        await server.receives(3)
        server.answer(2)
        #expect(await later.end == .loaded(OpeningServer.bytes))
        #expect(server.requests.count == 3)
    }
}

private func until(_ failure: Comment, _ condition: () -> Bool) async {
    let deadline = ContinuousClock.now + .seconds(10)
    while !condition() {
        guard ContinuousClock.now < deadline else { Issue.record(failure); return }
        try? await Task.sleep(for: .milliseconds(2))
    }
}

/// Stops the next one to pass until it is opened again.
private final class OpeningGate: @unchecked Sendable {
    private enum State { case open, closed, waiting }
    private let condition = NSCondition()
    private var state = State.open
    var isWaiting: Bool { condition.withLock { state == .waiting } }
    func close() { condition.withLock { state = .closed } }
    func open() { condition.withLock { state = .open; condition.broadcast() } }
    func pass() {
        condition.withLock {
            guard state == .closed else { return }
            state = .waiting
            while state == .waiting, condition.wait(until: Date(timeIntervalSinceNow: 10)) {}
        }
    }
}

/// One question of the player, for the opening range unless told otherwise: how it ended and what
/// it was given.
private final class OpeningQuestion: @unchecked Sendable {
    enum End: Equatable { case loaded(Data), failed(DulcetPlaybackFailure, Int), cancelled(Int) }
    private let lock = NSLock()
    private var received = Data()
    private var ends: [End] = []
    private let resource: DulcetURLSessionPlaybackResource
    private var operation: (any DulcetPlaybackResourceLoadOperation)?

    init(_ resource: DulcetURLSessionPlaybackResource, range: DulcetPlaybackByteRange = OpeningServer.range,
         whenItEnds: @escaping @Sendable () -> Void = {}) {
        self.resource = resource
        operation = resource.loadProgressively(.init(range: range, requiresAudioSignature: range.start == 0),
            receive: { [self] data, _ in lock.withLock { received.append(data) } },
            completion: { [self] outcome in
                lock.withLock {
                    switch outcome {
                    case .loaded: ends.append(.loaded(received))
                    case let .failed(error, _): ends.append(.failed(error, received.count))
                    case .cancelled: ends.append(.cancelled(received.count))
                    }
                }
                whenItEnds()
            })
    }
    func cancel() { operation?.cancel() }
    var hasEnded: Bool { lock.withLock { !ends.isEmpty } }

    var end: End? {
        get async {
            await until("the question was never answered") { lock.withLock { !ends.isEmpty } }
            return lock.withLock { ends.count == 1 && received.count == given ? ends.first : nil }
        }
    }
    private var given: Int {
        switch ends.first {
        case let .loaded(data): data.count
        case let .failed(_, count), let .cancelled(count): count
        case nil: 0
        }
    }
}

/// Holds every request until the test answers it.
private final class OpeningServer: @unchecked Sendable {
    static let range = DulcetPlaybackByteRange(start: 0, endInclusive: 7)
    static let later = DulcetPlaybackByteRange(start: 8, endInclusive: 15)
    static let bytes = Data("ID3-open".utf8)
    private let host = "\(UUID().uuidString.lowercased()).invalid"
    private let lock = NSLock()
    private var held: [OpeningURLProtocol] = []
    init() {
        OpeningURLProtocol.arrives.withLock { $0[host] = { [weak self] request in self?.lock.withLock { self?.held.append(request) } } }
    }
    deinit { OpeningURLProtocol.arrives.withLock { $0[host] = nil } }
    var requests: [OpeningURLProtocol] { lock.withLock { held } }

    func resource(routes: OpeningRoutes = OpeningRoutes(), validator: OpeningValidator = OpeningValidator(),
                  isPrefetch: Bool = false, heldBytes: DulcetPlaybackHeldBytes? = nil,
                  keptBytes: DulcetPlaybackKeptBytes? = nil) -> DulcetURLSessionPlaybackResource {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [OpeningURLProtocol.self]
        return DulcetURLSessionPlaybackResource(expectedContainer: .mp3, authorizer: OpeningAuthorizer("https://\(host)", routes),
            validator: validator, redirectEvaluator: routes, sessionConfiguration: configuration,
            isPrefetch: isPrefetch, heldBytes: heldBytes, keptBytes: keptBytes, transportRetry: .playback)
    }
    func receives(_ count: Int) async { await until("request \(count) did not arrive") { requests.count >= count } }
    /// `range` in place of the one that was asked for.
    func answer(_ number: Int, status: Int = 206, _ body: Data = OpeningServer.bytes, ofFile length: Int = 960,
                tag: String? = "\"v1\"", range: String? = nil) {
        answerHead(number, status: status, bytes: body.count, ofFile: length, tag: tag, range: range)
        answerBody(number, body)
    }
    func answerHead(_ number: Int, status: Int = 206, bytes: Int, ofFile length: Int = 960, tag: String? = "\"v1\"",
                    range: String? = nil) {
        guard number < requests.count else { return }
        requests[number].answerHead(status, bytes, length, tag, range)
    }
    func answerBody(_ number: Int, _ body: Data) {
        guard number < requests.count else { return }
        requests[number].answerBody(body)
    }
    func loseConnection(_ number: Int) {
        guard number < requests.count else { return }
        requests[number].loseConnection()
    }
}

private final class OpeningURLProtocol: URLProtocol, @unchecked Sendable {
    /// By host: what one test left running never reaches the next.
    static let arrives = OSAllocatedUnfairLock<[String: @Sendable (OpeningURLProtocol) -> Void]>(initialState: [:])
    private let ended = OSAllocatedUnfairLock(initialState: false)
    private var loop: RunLoop?
    var stopped: Bool { ended.withLock { $0 } }
    var generation: String? { request.value(forHTTPHeaderField: "X-Test-Route") }
    var range: String? { request.value(forHTTPHeaderField: "Range") }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        loop = .current
        Self.arrives.withLock { $0[request.url?.host() ?? ""] }?(self)
    }
    override func stopLoading() { ended.withLock { $0 = true } }

    func loseConnection() {
        loop?.perform { [self] in
            if !stopped { client?.urlProtocol(self, didFailWithError: URLError(.networkConnectionLost)) }
        }
    }
    func answerHead(_ status: Int, _ count: Int, _ length: Int, _ tag: String?, _ given: String?) {
        loop?.perform { [self] in
            guard !stopped else { return }
            var headers = ["Content-Type": "audio/mpeg", "Content-Length": "\(count)"]
            if status == 206 {
                let start = range.flatMap { Int($0.dropFirst(6).prefix { $0 != "-" }) } ?? 0
                headers["Content-Range"] = given ?? "bytes \(start)-\(start + count - 1)/\(length)"
            }
            headers["ETag"] = tag
            if status == 429 { headers["Retry-After"] = "0" }
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: request.url!, statusCode: status,
                httpVersion: "HTTP/1.1", headerFields: headers)!, cacheStoragePolicy: .notAllowed)
        }
    }
    func answerBody(_ body: Data) {
        loop?.perform { [self] in
            guard !stopped else { return }
            client?.urlProtocol(self, didLoad: body)
            client?.urlProtocolDidFinishLoading(self)
        }
    }
}

/// Authorizes on another thread, like the core, and notes the route's generation in the request.
private final class OpeningAuthorizer: DulcetPlaybackRequestAuthorizing, @unchecked Sendable {
    private let base: String
    private let routes: OpeningRoutes
    init(_ base: String, _ routes: OpeningRoutes) { self.base = base; self.routes = routes }
    func authorize(range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        let generation = routes.generation
        var request = URLRequest(url: URL(string: "\(base)/stream")!, timeoutInterval: 10)
        request.setValue("\(generation)", forHTTPHeaderField: "X-Test-Route")
        request.setValue("bytes=\(range.start)-\(range.endInclusive)", forHTTPHeaderField: "Range")
        let authorized = DulcetPlaybackAuthorizedRequest(request: request, routeBaseURL: base, routeGeneration: generation)
        DispatchQueue.global().async { [routes] in
            completion(.success(authorized))
            routes.noteDispatched()
        }
        return ImmediatePlaybackOperation()
    }
}

private final class OpeningValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    let hold = OpeningGate()
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        hold.pass()
        return RangeCheck().validate(response: response, expectedContainer: expectedContainer,
            requestedRange: requestedRange, requiresAudioSignature: requiresAudioSignature)
    }
}

/// What the core checks of an answer before a byte of it is used: a refusal, an error the server wrote
/// into a good answer, that the bytes are the range that was asked for, and how a song begins.
final class RangeCheck: DulcetPlaybackResponseValidating {
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        if response.statusCode == 401 { return .rejected(error: .authentication, refreshReason: .unauthorized) }
        let refused = DulcetPlaybackResponseValidation.rejected(error: .protocolViolation, refreshReason: .validationFailed)
        if response.body.prefix(64).range(of: Data("subsonic-response".utf8)) != nil { return refused }
        let length: Int64
        switch response.statusCode {
        case 206:
            guard let match = response.contentRange?.wholeMatch(of: #/bytes (\d+)-(\d+)\/(\d+)/#), let start = Int64(match.1),
                  let end = Int64(match.2), let total = Int64(match.3), start == requestedRange.start,
                  end <= requestedRange.endInclusive, end - start + 1 == Int64(response.body.count), total > end else { return refused }
            length = total
        case 200:
            guard requestedRange.start == 0, response.contentLength ?? Int64(response.body.count) == Int64(response.body.count) else { return refused }
            length = Int64(response.body.count)
        default: return refused
        }
        let signature = switch expectedContainer {
        case .flac: response.body.starts(with: Data("fLaC".utf8))
        default: response.body.starts(with: Data("ID3".utf8)) || response.body.starts(with: [0xff, 0xfb])
        }
        guard !requiresAudioSignature || signature else { return .rejected(error: .undecodable, refreshReason: nil) }
        return .accepted(contentInformation: .init(contentLength: length, supportsByteRanges: response.statusCode == 206,
            container: expectedContainer))
    }
}

/// One route at a time. Replacing it withdraws everything authorized before.
private final class OpeningRoutes: DulcetPlaybackScopedRedirectEvaluating, @unchecked Sendable {
    /// Holds back an answer that was already found.
    let hold = OpeningGate()
    private let lock = NSLock()
    private var current: Int64 = 1
    private var finished = 0
    var generation: Int64 { lock.withLock { current } }
    /// Attempts that did everything there is to do with their authorization.
    var dispatched: Int { lock.withLock { finished } }
    func noteDispatched() { lock.withLock { finished += 1 } }
    func replace() { lock.withLock { current += 1 } }

    func isCurrent(routeBaseURL: String, routeGeneration: Int64) -> Bool {
        let answer = routeGeneration == generation
        hold.pass()
        return answer
    }
    func evaluate(routeBaseURL: String, routeGeneration: Int64, sourceURL: URL, proposedURL: URL,
        redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision { .reject(.transport) }
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision { .reject(.transport) }
}
