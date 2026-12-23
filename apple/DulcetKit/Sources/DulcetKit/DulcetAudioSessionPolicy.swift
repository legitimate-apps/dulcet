import Foundation

#if os(iOS) || os(tvOS)
import AVFAudio
import notify
#elseif os(macOS)
import AppKit
import CoreAudio
#endif

public enum DulcetAudioSessionEvent: Equatable, Sendable {
    case interruptionBegan
    case interruptionEnded(systemAllowsResume: Bool)
    case routeChanged(
        old: DulcetPlaybackRouteKind,
        new: DulcetPlaybackRouteKind,
        becomingNoisy: Bool
    )
    case externalPlaybackBegan
    /// The system's media services restarted (iOS: `mediaServicesWereResetNotification`). Every
    /// audio object, the session's activation among them, is gone; the category is declared
    /// again at once, and the session must be activated again before audio can play.
    case mediaServicesReset
    /// The output changed, or began or ceased to take sound: ``DulcetAudioSessionManaging/output`` says which.
    case outputChanged
}

/// Where sound goes now. AVPlayer reports playing, and its clock runs on, whether or not the output takes
/// anything (OBSERVED on macOS 26.7, another app holding the output).
public struct DulcetAudioOutput: Equatable, Sendable {
    public let id: UInt32
    public let name: String
    /// The device takes sound from this app.
    public let isRunning: Bool
}

public protocol DulcetAudioSessionManaging: AnyObject, Sendable {
    func setEventHandler(_ handler: (@Sendable (DulcetAudioSessionEvent) -> Void)?)
    func activate() throws
    func deactivate()
    /// Answers at once, from what the system last said. Nil where the system does not say it.
    var output: DulcetAudioOutput? { get }
}

public extension DulcetAudioSessionManaging {
    var output: DulcetAudioOutput? { nil }
}

#if os(iOS) || os(tvOS)
public final class DulcetPlatformAudioSession: DulcetAudioSessionManaging, @unchecked Sendable {
    private let session: AVAudioSession
    private let notificationCenter: NotificationCenter
    private let lock = NSLock()
    private let interruptionOrder = NSLock()
    private var eventHandler: (@Sendable (DulcetAudioSessionEvent) -> Void)?
    private var observers: [NSObjectProtocol] = []
    /// Whether an interruption has begun and not yet ended. iOS 27 reports one interruption twice:
    /// the legacy began/ended notification and the life-cycle pair (inactive, then a resumption
    /// recommendation). Either may come first, and Apple notes the legacy end can fail to arrive.
    /// The first of each kind is published and its twin dropped: a second Began would read to the
    /// engine as an interruption of an already paused song and forget that it had been playing.
    private var interrupted = false

    public init(
        session: AVAudioSession = .sharedInstance(),
        notificationCenter: NotificationCenter = .default
    ) {
        self.session = session
        self.notificationCenter = notificationCenter
        observeSystemPolicy()
        configureCategory()
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("-dulcet-debug-audio-session-events") {
            injectSystemEventsOnRequest()
        }
        #endif
    }

    deinit {
        observers.forEach(notificationCenter.removeObserver)
        #if DEBUG
        debugNotifyTokens.forEach { notify_cancel($0) }
        #endif
    }

    public func setEventHandler(_ handler: (@Sendable (DulcetAudioSessionEvent) -> Void)?) {
        lock.lock()
        eventHandler = handler
        lock.unlock()
    }

    /// Declares the category up front, so the system routes this app as a music player (AirPlay,
    /// the route picker, silent-switch behaviour) before the first play rather than after it.
    public func configureCategory() {
        try? Self.applyCategory(to: session)
    }

    public func activate() throws {
        try Self.applyCategory(to: session)
        try session.setActive(true)
        // Active again by this app's own hand (a Play after an interruption whose end never
        // came): the next interruption is a new one and must be published.
        lock.withLock { interrupted = false }
    }

    /// `.playback` keeps playing with the silent switch on and in the background (with the audio
    /// background mode). `.longFormAudio` is Apple's route-sharing policy for music and podcast
    /// apps: it lets the system route this session to AirPlay 2 speakers the way Music does. No
    /// mixing option is supplied deliberately -- music takes focus from other audio (spec §12.9).
    private static func applyCategory(to session: AVAudioSession) throws {
        try session.setCategory(.playback, mode: .default, policy: .longFormAudio, options: [])
        // Dolby Atmos mixes are multichannel (spec §29.4): say so, as the system asks of a Now
        // Playing app that provides them, so it renders them spatially where it can.
        // Never a reason to refuse playback: a session that cannot say it still plays stereo.
        try? session.setSupportsMultichannelContent(true)
    }

    public func deactivate() {
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func observeSystemPolicy() {
        observers.append(notificationCenter.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: session,
            queue: nil
        ) { [weak self] notification in
            self?.handleInterruption(notification)
        })
        if #available(iOS 27.0, tvOS 27.0, *) {
            observers.append(notificationCenter.addObserver(
                forName: AVAudioSession.didBecomeInactiveNotification,
                object: session,
                queue: nil
            ) { [weak self] notification in
                // Only an interruption: the SDK attaches an interruption context only when
                // another app (a call, Siri, other audio) took the session. A system
                // deactivation without one gets no resumption recommendation, so pausing on it
                // would leave the song paused for good.
                guard let context = notification.userInfo?[AVAudioSession.deactivationContextKey]
                    as? AVAudioSession.DeactivationContext,
                      context.source == .system, context.interruptionContext != nil else { return }
                self?.interruptionBegan()
            })
            observers.append(notificationCenter.addObserver(
                forName: AVAudioSession.resumptionRecommendationNotification,
                object: session,
                queue: nil
            ) { [weak self] notification in
                guard let context = notification.userInfo?[AVAudioSession.resumptionContextKey]
                    as? AVAudioSession.ResumptionContext else { return }
                self?.interruptionEnded(systemAllowsResume: context.recommendation == .shouldResume)
            })
        }
        observers.append(notificationCenter.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: session,
            queue: nil
        ) { [weak self] notification in
            self?.handleRouteChange(notification)
        })
        observers.append(notificationCenter.addObserver(
            forName: AVAudioSession.silenceSecondaryAudioHintNotification,
            object: session,
            queue: nil
        ) { [weak self] notification in
            guard let rawValue = notification.userInfo?[AVAudioSessionSilenceSecondaryAudioHintTypeKey]
                as? UInt,
                  AVAudioSession.SilenceSecondaryAudioHintType(rawValue: rawValue) == .begin else {
                return
            }
            self?.publish(.externalPlaybackBegan)
        })
        observers.append(notificationCenter.addObserver(
            forName: AVAudioSession.mediaServicesWereResetNotification,
            object: session,
            queue: nil
        ) { [weak self] _ in
            // Apple's guidance: after a reset, set the session up again from scratch.
            self?.configureCategory()
            self?.publish(.mediaServicesReset)
        })
    }

    #if DEBUG
    private var debugNotifyTokens: [Int32] = []

    /// Debug builds launched with `-dulcet-debug-audio-session-events` post the system's own
    /// audio-session notifications, with the system's user-info, when a Darwin notification named
    /// `dulcet.debug.audio-session.<event>` arrives (`xcrun simctl spawn <device> notifyutil -p ...`).
    /// A simulator cannot ring a call or unplug headphones; this drives every step after the
    /// system's notification -- this observer, the engine, AVPlayer and Now Playing -- unchanged.
    /// The system's own side (deactivating the session for a call) is not reproduced.
    private func injectSystemEventsOnRequest() {
        let session = self.session
        let center = notificationCenter
        let events: [(String, Notification.Name, [AnyHashable: Any])] = [
            ("interruption-began", AVAudioSession.interruptionNotification,
             [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.began.rawValue]),
            ("interruption-ended-resume", AVAudioSession.interruptionNotification,
             [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.ended.rawValue,
              AVAudioSessionInterruptionOptionKey: AVAudioSession.InterruptionOptions.shouldResume.rawValue]),
            ("interruption-ended", AVAudioSession.interruptionNotification,
             [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.ended.rawValue,
              AVAudioSessionInterruptionOptionKey: UInt(0)]),
            ("route-unplugged", AVAudioSession.routeChangeNotification,
             [AVAudioSessionRouteChangeReasonKey: AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue]),
            ("route-plugged", AVAudioSession.routeChangeNotification,
             [AVAudioSessionRouteChangeReasonKey: AVAudioSession.RouteChangeReason.newDeviceAvailable.rawValue]),
            ("media-services-reset", AVAudioSession.mediaServicesWereResetNotification, [:]),
        ]
        for (event, name, userInfo) in events {
            var token: Int32 = 0
            let status = notify_register_dispatch("dulcet.debug.audio-session.\(event)", &token, .main) { _ in
                center.post(name: name, object: session, userInfo: userInfo)
            }
            if status == NOTIFY_STATUS_OK { debugNotifyTokens.append(token) }
        }
    }
    #endif

    private func handleInterruption(_ notification: Notification) {
        guard let rawType = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: rawType) else { return }
        switch type {
        case .began:
            // An interruption that only records that the system suspended this app while it was
            // silent is not a call or Siri taking the audio; pausing on it would stop nothing
            // and mark the queue interrupted. Apple's guidance is to ignore it.
            // iOS only: tvOS does not publish the reason key.
            #if os(iOS)
            if let rawReason = notification.userInfo?[AVAudioSessionInterruptionReasonKey] as? UInt,
               AVAudioSession.InterruptionReason(rawValue: rawReason) == .appWasSuspended {
                return
            }
            #endif
            interruptionBegan()
        case .ended:
            let rawOptions = notification.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            interruptionEnded(
                systemAllowsResume: AVAudioSession.InterruptionOptions(rawValue: rawOptions)
                    .contains(.shouldResume)
            )
        @unknown default:
            break
        }
    }

    // Deciding and publishing happen under one lock, so the two families, posted on different
    // threads, reach the engine in the order they were decided (the handler only enqueues).
    private func interruptionBegan() {
        interruptionOrder.withLock {
            let first = lock.withLock {
                defer { interrupted = true }
                return !interrupted
            }
            if first { publish(.interruptionBegan) }
        }
    }

    private func interruptionEnded(systemAllowsResume: Bool) {
        interruptionOrder.withLock {
            let first = lock.withLock {
                defer { interrupted = false }
                return interrupted
            }
            if first { publish(.interruptionEnded(systemAllowsResume: systemAllowsResume)) }
        }
    }

    private func handleRouteChange(_ notification: Notification) {
        let oldRoute = notification.userInfo?[AVAudioSessionRouteChangePreviousRouteKey]
            as? AVAudioSessionRouteDescription
        let rawReason = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
        let reason = rawReason.flatMap(AVAudioSession.RouteChangeReason.init(rawValue:))
        publish(.routeChanged(
            old: routeKind(oldRoute),
            new: routeKind(session.currentRoute),
            becomingNoisy: reason == .oldDeviceUnavailable
        ))
    }

    private func routeKind(_ route: AVAudioSessionRouteDescription?) -> DulcetPlaybackRouteKind {
        guard let port = route?.outputs.first?.portType else { return .unknown }
        switch port {
        case .builtInReceiver, .builtInSpeaker:
            return .builtIn
        case .headphones, .headsetMic, .lineOut, .usbAudio:
            return .wired
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE:
            return .bluetooth
        case .HDMI:
            return .hdmi
        case .airPlay:
            return .remote
        default:
            return .unknown
        }
    }

    private func publish(_ event: DulcetAudioSessionEvent) {
        lock.lock()
        let handler = eventHandler
        lock.unlock()
        handler?(event)
    }
}
#elseif os(macOS)
/// macOS has no AVAudioSession. Core Audio still reports output-route replacement, and whether the output
/// takes this app's sound.
///
/// Every question goes from ``routeQueue``: with an audio driver that hangs, one can take 10 seconds and more
/// (OBSERVED), so neither the main thread nor the player's queue may ask.
public final class DulcetPlatformAudioSession: DulcetAudioSessionManaging, @unchecked Sendable {
    private let lock = NSLock()
    private var eventHandler: (@Sendable (DulcetAudioSessionEvent) -> Void)?
    private var currentOutput: DulcetAudioOutput?
    private let routeQueue = DispatchQueue(label: "com.legitimateapps.dulcet.audio-route")
    // On `routeQueue`.
    private var currentRoute: DulcetPlaybackRouteKind = .unknown
    private var device = AudioDeviceID(kAudioObjectUnknown)
    private var routeListener: AudioObjectPropertyListenerBlock?
    private var runningListener: AudioObjectPropertyListenerBlock?
    private var wakeObserver: NSObjectProtocol?

    public init() {
        routeListener = { [weak self] _, _ in self?.routeDidChange() }
        runningListener = { [weak self] _, _ in self?.readOutput() }
        // An output can take its time to come back with the Mac.
        wakeObserver = NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didWakeNotification, object: nil, queue: nil
        ) { [weak self] _ in self?.publish(.outputChanged) }
        routeQueue.async { [weak self] in
            guard let self, let routeListener else { return }
            Self.listen(true, to: AudioObjectID(kAudioObjectSystemObject), kAudioHardwarePropertyDefaultOutputDevice,
                        on: routeQueue, routeListener)
            device = Self.defaultOutputDevice
            currentRoute = Self.route(of: device)
            watchDevice(true)
            readOutput()
        }
    }

    deinit {
        if let wakeObserver { NSWorkspace.shared.notificationCenter.removeObserver(wakeObserver) }
        guard let routeListener else { return }
        // Not here: the last owner may be the main thread.
        let (queue, device, runningListener) = (routeQueue, device, runningListener)
        queue.async {
            Self.listen(false, to: AudioObjectID(kAudioObjectSystemObject), kAudioHardwarePropertyDefaultOutputDevice,
                        on: queue, routeListener)
            if let runningListener { Self.listen(false, to: device, kAudioDevicePropertyDeviceIsRunning, on: queue, runningListener) }
        }
    }

    public var output: DulcetAudioOutput? { lock.withLock { currentOutput } }

    public func setEventHandler(_ handler: (@Sendable (DulcetAudioSessionEvent) -> Void)?) {
        lock.lock()
        eventHandler = handler
        lock.unlock()
    }

    public func activate() throws {}
    public func deactivate() {}

    private func routeDidChange() {
        watchDevice(false)
        device = Self.defaultOutputDevice
        let (oldRoute, newRoute) = (currentRoute, Self.route(of: device))
        currentRoute = newRoute
        watchDevice(true)
        if oldRoute != newRoute {
            publish(.routeChanged(
                old: oldRoute,
                new: newRoute,
                becomingNoisy: DulcetMacAudioRouteClassifier.becomingNoisy(old: oldRoute, new: newRoute)
            ))
        }
        readOutput()
    }

    private func readOutput() {
        // AirPlay is left out: whether this answer can be relied on there is not known.
        let output: DulcetAudioOutput? = if currentRoute == .remote || device == kAudioObjectUnknown {
            nil
        } else if let isRunning = Self.read(kAudioDevicePropertyDeviceIsRunning, of: device, as: UInt32(0)) {
            DulcetAudioOutput(id: device, name: Self.name(of: device), isRunning: isRunning != 0)
        } else {
            nil
        }
        lock.withLock { currentOutput = output }
        publish(.outputChanged)
    }

    private func publish(_ event: DulcetAudioSessionEvent) { lock.withLock { eventHandler }?(event) }

    private func watchDevice(_ on: Bool) {
        guard device != kAudioObjectUnknown, let runningListener else { return }
        Self.listen(on, to: device, kAudioDevicePropertyDeviceIsRunning, on: routeQueue, runningListener)
    }

    private static func listen(_ on: Bool, to object: AudioObjectID, _ selector: AudioObjectPropertySelector,
                               on queue: DispatchQueue, _ listener: @escaping AudioObjectPropertyListenerBlock) {
        var address = address(selector)
        if on {
            AudioObjectAddPropertyListenerBlock(object, &address, queue, listener)
        } else {
            AudioObjectRemovePropertyListenerBlock(object, &address, queue, listener)
        }
    }

    private static func address(_ selector: AudioObjectPropertySelector) -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal,
                                   mElement: kAudioObjectPropertyElementMain)
    }

    private static func read<Value: BitwiseCopyable>(_ selector: AudioObjectPropertySelector, of object: AudioObjectID,
                                                     as initial: Value) -> Value? {
        var (value, size, address) = (initial, UInt32(MemoryLayout<Value>.size), address(selector))
        return AudioObjectGetPropertyData(object, &address, 0, nil, &size, &value) == noErr ? value : nil
    }

    private static func name(of device: AudioDeviceID) -> String {
        read(kAudioObjectPropertyName, of: device, as: UnsafeRawPointer?.none)
            .flatMap { $0 }.map { Unmanaged<CFString>.fromOpaque($0).takeRetainedValue() as String } ?? ""
    }

    private static var defaultOutputDevice: AudioDeviceID {
        read(kAudioHardwarePropertyDefaultOutputDevice, of: AudioObjectID(kAudioObjectSystemObject),
             as: AudioDeviceID(kAudioObjectUnknown)) ?? AudioDeviceID(kAudioObjectUnknown)
    }

    private static func route(of device: AudioDeviceID) -> DulcetPlaybackRouteKind {
        guard device != kAudioObjectUnknown else { return .unknown }
        return read(kAudioDevicePropertyTransportType, of: device, as: UInt32(0))
            .map(DulcetMacAudioRouteClassifier.kind(transportType:)) ?? .unknown
    }
}

enum DulcetMacAudioRouteClassifier {
    static func kind(transportType: UInt32) -> DulcetPlaybackRouteKind {
        switch transportType {
        case kAudioDeviceTransportTypeBuiltIn:
            return .builtIn
        case kAudioDeviceTransportTypeUSB, kAudioDeviceTransportTypePCI,
             kAudioDeviceTransportTypeFireWire, kAudioDeviceTransportTypeThunderbolt:
            return .wired
        case kAudioDeviceTransportTypeBluetooth, kAudioDeviceTransportTypeBluetoothLE:
            return .bluetooth
        case kAudioDeviceTransportTypeHDMI, kAudioDeviceTransportTypeDisplayPort:
            return .hdmi
        case kAudioDeviceTransportTypeAirPlay:
            return .remote
        default:
            return .unknown
        }
    }

    static func becomingNoisy(
        old: DulcetPlaybackRouteKind,
        new: DulcetPlaybackRouteKind
    ) -> Bool {
        (old == .wired || old == .bluetooth || old == .remote) && new == .builtIn
    }
}
#endif
