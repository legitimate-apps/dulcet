import Foundation
#if os(iOS) || os(tvOS)
import AVFoundation
#elseif os(macOS)
import CoreAudio
import IOKit
#endif
#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#endif

/// The Dolby Atmos switch (spec §29.4), with Apple Music's three choices in Apple Music's order.
/// The raw values are what the device stores.
public enum DulcetDolbyAtmosMode: String, CaseIterable, Sendable, Hashable, Identifiable {
    case automatic
    case alwaysOn
    case off

    public var id: String { rawValue }

    /// A stored name; Automatic, the default, for none or one this build does not know.
    public init(storedName: String?) {
        self = storedName.flatMap(Self.init(rawValue:)) ?? .automatic
    }

    var label: String {
        switch self {
        case .automatic: DulcetStrings.dolbyAtmosAutomatic
        case .alwaysOn: DulcetStrings.dolbyAtmosAlwaysOn
        case .off: DulcetStrings.dolbyAtmosOff
        }
    }
}

/// What the current audio output can do with a multichannel mix.
public struct DulcetAtmosOutput: Sendable, Hashable, CustomStringConvertible {
    /// An output port the system renders Spatial Audio on (AirPods, the iPhone's speaker).
    public let spatialAudioEnabled: Bool
    /// The most channels the output takes: more than two is HDMI or an AirPlay receiver in surround.
    public let outputChannels: Int

    public init(spatialAudioEnabled: Bool, outputChannels: Int) {
        self.spatialAudioEnabled = spatialAudioEnabled
        self.outputChannels = outputChannels
    }

    /// Automatic plays the mix here (ASSUMED to match Apple Music's Automatic, spec §29.4).
    public var rendersAtmos: Bool { spatialAudioEnabled || outputChannels > 2 }

    /// The Mac outputs Apple Music's Automatic plays Dolby Atmos on: the speakers of a MacBook or an
    /// iMac, and Apple's and Beats' Bluetooth headphones (support.apple.com/109354). macOS has no
    /// public Spatial Audio state for an output, so the device says what it is.
    static func macPlaysSpatialAudio(isBuiltIn: Bool, isInternalSpeaker: Bool, isBluetooth: Bool,
                                     name: String, model: String, macModel: String) -> Bool {
        if isBuiltIn { return isInternalSpeaker && (macModel.hasPrefix("MacBook") || macModel.hasPrefix("iMac")) }
        // A Bluetooth device's model ends in its maker's code; 4c is Apple, Beats included.
        return isBluetooth && (model.lowercased().hasSuffix(" 4c") || name.contains("AirPods") || name.contains("Beats"))
    }

    public var description: String { "spatial=\(spatialAudioEnabled) channels=\(outputChannels)" }

    public static let stereo = DulcetAtmosOutput(spatialAudioEnabled: false, outputChannels: 2)
}

/// Whether a song is asked for in its Dolby Atmos mix. The server's own advertisement of
/// `dulcetAtmos` is the core's gate on the same request; this is the listener's half.
public enum DulcetAtmosDecision {
    public static func asksForAtmos(mode: DulcetDolbyAtmosMode, output: DulcetAtmosOutput, songHasMix: Bool) -> Bool {
        guard songHasMix else { return false }
        switch mode {
        case .alwaysOn: return true
        case .off: return false
        case .automatic: return output.rendersAtmos
        }
    }
}

/// The stereo fallback (spec §29.4): the attempt that asked for the mix failed before it started
/// with error 70, the server's answer for a song it has no mix of. Returns the song to play again
/// in stereo, or nil for every other event, which takes its ordinary path.
public enum DulcetAtmosFallback {
    public static func itemFallingBack(
        _ event: DulcetPlaybackEvent,
        atmosAttempt: (attemptID: String, item: DulcetProviderItemID)?
    ) -> DulcetProviderItemID? {
        guard let atmosAttempt, case let .failedBeforeStart(attemptID, error) = event,
              attemptID.rawValue == atmosAttempt.attemptID, error == .server(code: 70) else { return nil }
        return atmosAttempt.item
    }
}

/// The device's Dolby Atmos setting, as the production composition supplies it.
@MainActor
public protocol DulcetDolbyAtmosSetting: AnyObject {
    var mode: DulcetDolbyAtmosMode { get }
    /// Applies from the next song; what is playing goes on.
    func setMode(_ mode: DulcetDolbyAtmosMode)
    /// The switch in Now Playing: sets the mode, and the song that plays changes with it.
    func switchPlaying(on: Bool)
}

public extension DulcetDolbyAtmosMode {
    /// What On in Now Playing means: Automatic where that plays the mix, else Always On.
    static func switched(on: Bool, output: DulcetAtmosOutput) -> DulcetDolbyAtmosMode {
        guard on else { return .off }
        return output.rendersAtmos ? .automatic : .alwaysOn
    }
}

#if os(iOS) || os(tvOS)
/// The current output's Atmos capability, read from the audio session, and told when it changes:
/// a route change, or the system turning Spatial Audio on or off for the route.
public final class DulcetAtmosOutputMonitor: @unchecked Sendable {
    private let session: AVAudioSession
    private let notificationCenter: NotificationCenter
    private var observers: [NSObjectProtocol] = []
    private let lock = NSLock()
    private var handler: (@Sendable () -> Void)?

    public init(session: AVAudioSession = .sharedInstance(), notificationCenter: NotificationCenter = .default) {
        self.session = session
        self.notificationCenter = notificationCenter
        for name in [AVAudioSession.routeChangeNotification, AVAudioSession.spatialPlaybackCapabilitiesChangedNotification] {
            observers.append(notificationCenter.addObserver(forName: name, object: session, queue: nil) { [weak self] _ in
                guard let self else { return }
                let handler = self.lock.withLock { self.handler }
                handler?()
            })
        }
    }

    deinit { observers.forEach(notificationCenter.removeObserver) }

    public var current: DulcetAtmosOutput {
        DulcetAtmosOutput(
            spatialAudioEnabled: session.currentRoute.outputs.contains { $0.isSpatialAudioEnabled },
            outputChannels: session.maximumOutputNumberOfChannels
        )
    }

    /// Called on an arbitrary thread.
    public func setChangeHandler(_ handler: (@Sendable () -> Void)?) {
        lock.withLock { self.handler = handler }
    }
}
#elseif os(macOS)
/// The Mac has no audio session, so the default output device answers: what it is
/// (``DulcetAtmosOutput/macPlaysSpatialAudio(isBuiltIn:isInternalSpeaker:isBluetooth:name:model:macModel:)``)
/// and how many channels it takes (HDMI to a receiver, a multichannel interface).
public final class DulcetAtmosOutputMonitor: @unchecked Sendable {
    private let lock = NSLock()
    private var handler: (@Sendable () -> Void)?
    private var listener: AudioObjectPropertyListenerBlock?
    private var address = AudioObjectPropertyAddress(
        mSelector: kAudioHardwarePropertyDefaultOutputDevice,
        mScope: kAudioObjectPropertyScopeGlobal,
        mElement: kAudioObjectPropertyElementMain
    )

    public init() {
        let block: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            guard let self else { return }
            let handler = self.lock.withLock { self.handler }
            handler?()
        }
        listener = block
        AudioObjectAddPropertyListenerBlock(AudioObjectID(kAudioObjectSystemObject), &address, nil, block)
    }

    deinit {
        if let listener {
            AudioObjectRemovePropertyListenerBlock(AudioObjectID(kAudioObjectSystemObject), &address, nil, listener)
        }
    }

    public var current: DulcetAtmosOutput {
        guard let device = Self.defaultOutput() else { return .stereo }
        let transport = Self.number(device, kAudioDevicePropertyTransportType)
        return DulcetAtmosOutput(
            spatialAudioEnabled: DulcetAtmosOutput.macPlaysSpatialAudio(
                isBuiltIn: transport == kAudioDeviceTransportTypeBuiltIn,
                isInternalSpeaker: Self.number(device, kAudioDevicePropertyDataSource, kAudioObjectPropertyScopeOutput)
                    == Self.internalSpeaker,
                isBluetooth: transport == kAudioDeviceTransportTypeBluetooth || transport == kAudioDeviceTransportTypeBluetoothLE,
                name: Self.text(device, kAudioObjectPropertyName),
                model: Self.text(device, kAudioDevicePropertyModelUID),
                macModel: Self.macModel),
            outputChannels: Self.outputChannels(device)
        )
    }

    /// 'ispk', which IOKit's audio headers name only for drivers.
    private static let internalSpeaker: UInt32 = 0x6973_706B

    /// "MacBook Air (M1, 2020)" on Apple silicon; an Intel Mac has only its model code.
    private static let macModel: String = {
        let entry = IORegistryEntryFromPath(kIOMainPortDefault, "IODeviceTree:/product")
        if entry != 0 {
            defer { IOObjectRelease(entry) }
            if let name = IORegistryEntryCreateCFProperty(entry, "product-name" as CFString, nil, 0)?.takeRetainedValue() as? Data {
                return String(decoding: name.prefix { $0 != 0 }, as: UTF8.self)
            }
        }
        var size = 0
        guard sysctlbyname("hw.model", nil, &size, nil, 0) == 0, size > 0 else { return "" }
        var model = [UInt8](repeating: 0, count: size)
        guard sysctlbyname("hw.model", &model, &size, nil, 0) == 0 else { return "" }
        return String(decoding: model.prefix { $0 != 0 }, as: UTF8.self)
    }()

    private static func number(_ device: AudioObjectID, _ selector: AudioObjectPropertySelector,
                               _ scope: AudioObjectPropertyScope = kAudioObjectPropertyScopeGlobal) -> UInt32? {
        var address = AudioObjectPropertyAddress(mSelector: selector, mScope: scope, mElement: kAudioObjectPropertyElementMain)
        var value: UInt32 = 0
        var size = UInt32(MemoryLayout<UInt32>.size)
        return AudioObjectGetPropertyData(device, &address, 0, nil, &size, &value) == noErr ? value : nil
    }

    private static func text(_ device: AudioObjectID, _ selector: AudioObjectPropertySelector) -> String {
        var address = AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal,
                                                 mElement: kAudioObjectPropertyElementMain)
        var value: Unmanaged<CFString>?
        var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
        guard AudioObjectGetPropertyData(device, &address, 0, nil, &size, &value) == noErr else { return "" }
        return value?.takeRetainedValue() as String? ?? ""
    }

    public func setChangeHandler(_ handler: (@Sendable () -> Void)?) {
        lock.withLock { self.handler = handler }
    }

    private static func defaultOutput() -> AudioObjectID? {
        var device = AudioObjectID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout<AudioObjectID>.size)
        var deviceAddress = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &deviceAddress, 0, nil, &size, &device) == noErr,
              device != kAudioObjectUnknown else { return nil }
        return device
    }

    private static func outputChannels(_ device: AudioObjectID) -> Int {
        var configAddress = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyStreamConfiguration,
            mScope: kAudioObjectPropertyScopeOutput,
            mElement: kAudioObjectPropertyElementMain
        )
        var configSize: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(device, &configAddress, 0, nil, &configSize) == noErr, configSize > 0 else { return 2 }
        let raw = UnsafeMutableRawPointer.allocate(byteCount: Int(configSize), alignment: MemoryLayout<AudioBufferList>.alignment)
        defer { raw.deallocate() }
        guard AudioObjectGetPropertyData(device, &configAddress, 0, nil, &configSize, raw) == noErr else { return 2 }
        let buffers = UnsafeMutableAudioBufferListPointer(raw.assumingMemoryBound(to: AudioBufferList.self))
        let channels = buffers.reduce(0) { $0 + Int($1.mNumberChannels) }
        return channels > 0 ? channels : 2
    }
}
#endif

#if os(macOS) || os(iOS) || os(tvOS)
/// Apple Music's "Dolby Atmos" mark on Now Playing, between the times, while the mix is what
/// plays. Words, not Dolby's logo; an album names it in its metadata line instead.
struct DulcetDolbyAtmosMark: View {
    var pair: DulcetRegisteredContrastPair = .secondaryTextOnWindow

    var body: some View {
        Text(DulcetStrings.dolbyAtmos)
            .font(.caption.weight(.semibold))
            .lineLimit(1)
            .fixedSize()
            .dulcetForeground(pair)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(DulcetStrings.dolbyAtmos)
            .accessibilityIdentifier("dulcet.dolby-atmos")
    }
}

/// Which of the two a song with a mix plays, as the rows of a menu.
struct DulcetDolbyAtmosChoice: View {
    @Environment(DulcetPresentationStore.self) private var store
    let playsMix: Bool

    var body: some View {
        Picker(DulcetStrings.dolbyAtmosSwitchTitle, selection: Binding(
            get: { playsMix }, set: { store.switchDolbyAtmos(on: $0) }
        )) {
            Text(DulcetStrings.dolbyAtmos).tag(true)
            Text(DulcetStrings.stereo).tag(false)
        }
        .pickerStyle(.inline)
    }
}

#if !os(tvOS)
/// The mark as a switch: a song with a mix says between the times which of the two plays, and its
/// menu changes it. Settings keeps Automatic and Always On.
struct DulcetDolbyAtmosSwitch: View {
    let playsMix: Bool

    var body: some View {
        Menu {
            DulcetDolbyAtmosChoice(playsMix: playsMix)
        } label: {
            HStack(spacing: DulcetSpacing.xxs) {
                Text(playsMix ? DulcetStrings.dolbyAtmos : DulcetStrings.stereo)
                    .fontWeight(.semibold)
                Image(systemName: "chevron.up.chevron.down").imageScale(.small)
            }
            .font(.caption)
            .lineLimit(1)
            .fixedSize()
            // A finger's height without a taller row; more below, as the scrubber is right above.
            .padding(.top, DulcetSpacing.xs)
            .padding(.bottom, DulcetSpacing.lg)
            .contentShape(Rectangle())
            .padding(.top, -DulcetSpacing.xs)
            .padding(.bottom, -DulcetSpacing.lg)
        }
        .buttonStyle(.plain)
        .menuIndicator(.hidden)
        .fixedSize()
        .dulcetForeground(.primaryTextOnWindow)
        .accessibilityLabel(DulcetStrings.dolbyAtmosSwitchTitle)
        .accessibilityValue(playsMix ? DulcetStrings.dolbyAtmos : DulcetStrings.stereo)
        .accessibilityIdentifier("dulcet.dolby-atmos")
    }
}
#endif

/// The Dolby Atmos row of the playback settings, next to Streaming Quality: Automatic, Always On or Off.
struct DulcetDolbyAtmosSection: View {
    @Bindable var store: DulcetPresentationStore
    var inForm = false

    var body: some View {
        if let mode = store.dolbyAtmos {
#if os(tvOS)
            DulcetTVFormSection(footnote: DulcetStrings.dolbyAtmosFootnote) {
                picker(mode)
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.dolby-atmos-setting")
#else
            if inForm {
                Section {
                    picker(mode)
                } footer: {
                    DulcetSettingNote(DulcetStrings.dolbyAtmosFootnote)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.dolby-atmos-setting")
            } else {
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    picker(mode)
                    Text(DulcetStrings.dolbyAtmosFootnote)
                        .font(.callout)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(nil)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.dolby-atmos-setting")
            }
#endif
        }
    }

    @ViewBuilder
    private func picker(_ selection: DulcetDolbyAtmosMode) -> some View {
#if os(tvOS)
        NavigationLink {
            DulcetTVFormPage {
                DulcetTVFormSection(footnote: DulcetStrings.dolbyAtmosFootnote) {
                    ForEach(DulcetDolbyAtmosMode.allCases) { mode in
                        Button { store.setDolbyAtmos(mode) } label: {
                            DulcetTVFormRowLabel(title: mode.label, trailing: mode == selection ? .checkmark : .none)
                        }
                        .accessibilityIdentifier("dulcet.dolby-atmos-setting.\(mode.rawValue)")
                        .accessibilityAddTraits(mode == selection ? .isSelected : [])
                    }
                }
            }
            .dulcetNavigationTitle(DulcetStrings.dolbyAtmos, keepsTVNavigationBar: true)
        } label: { DulcetTVFormRowLabel(title: DulcetStrings.dolbyAtmos, value: selection.label, trailing: .disclosure) }
        .accessibilityIdentifier("dulcet.dolby-atmos-setting.mode")
#else
        Picker(DulcetStrings.dolbyAtmos, selection: Binding(
            get: { selection },
            set: { store.setDolbyAtmos($0) }
        )) {
            ForEach(DulcetDolbyAtmosMode.allCases) { mode in
                Text(mode.label).tag(mode)
            }
        }
        // A menu like Streaming Quality and Crossfade on the same page.
        .pickerStyle(.menu)
        .accessibilityIdentifier("dulcet.dolby-atmos-setting.mode")
#endif
    }
}
#endif
