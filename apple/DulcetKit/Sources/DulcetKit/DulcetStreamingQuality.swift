#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if os(macOS)
import AppKit
#endif

/// How much of the original a stream may carry (spec §12.5). The raw values are the core's stored
/// names for the same choices, so a value written on one platform reads the same on another.
public enum DulcetStreamingQuality: String, CaseIterable, Sendable, Hashable, Identifiable {
    case automatic
    case original
    case kbps320 = "320"
    case kbps256 = "256"
    case kbps192 = "192"
    case kbps128 = "128"
    case kbps96 = "96"

    public var id: String { rawValue }

    /// The cap in kilobits per second; nil for the original or an unresolved automatic choice.
    public var maxBitRateKbps: Int? { Int(rawValue) }

    var label: String {
        if self == .automatic { return DulcetStrings.streamingQualityAutomatic }
        guard let kbps = maxBitRateKbps else { return DulcetStrings.streamingQualityOriginal }
        return DulcetStrings.streamingQualityKbps(kbps)
    }
}

/// One choice for an unmetered network (Wi-Fi, Ethernet), one for a metered one (cellular, or a
/// network the system treats as expensive or constrained).
public struct DulcetStreamingQualityPreference: Sendable, Hashable {
    public var unmetered: DulcetStreamingQuality
    public var metered: DulcetStreamingQuality

    public init(unmetered: DulcetStreamingQuality, metered: DulcetStreamingQuality) {
        self.unmetered = unmetered
        self.metered = metered
    }
}

/// The device's streaming-quality setting, as the production composition supplies it. Saving a
/// choice applies it from the next item; nothing playing restarts for it.
@MainActor
public protocol DulcetStreamingQualitySetting: AnyObject {
    var preference: DulcetStreamingQualityPreference { get }
    func setPreference(_ preference: DulcetStreamingQualityPreference)
}

/// How much of the original a new download may carry (spec §12.5, §14.5). Uses the same stored
/// wire names and labels as ``DulcetStreamingQuality``, without Automatic.
public enum DulcetDownloadQuality: String, CaseIterable, Sendable, Hashable, Identifiable {
    case original
    case kbps320 = "320"
    case kbps256 = "256"
    case kbps192 = "192"
    case kbps128 = "128"
    case kbps96 = "96"

    public var id: String { rawValue }

    /// The cap in kilobits per second; nil for the original file.
    public var maxBitRateKbps: Int? { Int(rawValue) }

    public var label: String {
        guard let kbps = maxBitRateKbps else { return DulcetStrings.streamingQualityOriginal }
        return DulcetStrings.streamingQualityKbps(kbps)
    }
}

/// The device's download-quality setting, installed by the production composition on platforms
/// that support downloads. Saving a choice applies to new downloads; finished downloads stay as
/// they are.
@MainActor
public protocol DulcetDownloadQualitySetting: AnyObject {
    var quality: DulcetDownloadQuality { get }
    func setQuality(_ quality: DulcetDownloadQuality)
}

/// The Audio Quality section of the settings screen: streaming quality on unmetered and metered
/// networks, and (on iOS, iPadOS and macOS) download quality. Apple TV has no downloads and keeps
/// its two streaming rows.
struct DulcetStreamingQualitySection: View {
    @Bindable var store: DulcetPresentationStore
    var inForm = false

#if os(macOS) || os(tvOS)
    private let unmeteredTitle = DulcetStrings.streamingQualityStandardNetworks
    private let meteredTitle = DulcetStrings.streamingQualityLimitedNetworks
    private let fixedFootnote = DulcetStrings.streamingQualityLimitedFootnote
    private let fixedDownloadsFootnote = DulcetStrings.audioQualityLimitedDownloadsFootnote
#else
    private let unmeteredTitle = DulcetStrings.streamingQualityUnmetered
    private let meteredTitle = DulcetStrings.streamingQualityMetered
    private let fixedFootnote = DulcetStrings.streamingQualityFootnote
    private let fixedDownloadsFootnote = DulcetStrings.audioQualityDownloadsFootnote
#endif

    private var downloadChoice: DulcetDownloadQuality? {
#if os(tvOS)
        nil
#else
        store.downloadQuality
#endif
    }

    private func footnote(for preference: DulcetStreamingQualityPreference?, downloadQuality: DulcetDownloadQuality?) -> String {
        guard let preference else {
            return DulcetStrings.audioQualityOnlyDownloadsFootnote
        }
        let hasAutomatic = preference.unmetered == .automatic || preference.metered == .automatic
        if downloadQuality != nil {
            return hasAutomatic ? DulcetStrings.audioQualityAutomaticDownloadsFootnote : fixedDownloadsFootnote
        }
        return hasAutomatic ? DulcetStrings.streamingQualityAutomaticFootnote : fixedFootnote
    }

    var body: some View {
        let preference = store.streamingQuality
        let downloads = downloadChoice
        if preference != nil || downloads != nil {
            let footerText = footnote(for: preference, downloadQuality: downloads)
#if os(tvOS)
            if let preference {
                DulcetTVFormSection(title: DulcetStrings.streamingQualityTitle, footnote: footerText) {
                    choices(preference, downloadQuality: nil)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.streaming-quality")
            }
#else
            if inForm {
                Section {
                    choices(preference, downloadQuality: downloads)
                } header: {
                    Text(DulcetStrings.streamingQualityTitle)
                } footer: {
                    DulcetSettingNote(footerText)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.streaming-quality")
            } else {
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    Text(DulcetStrings.streamingQualityTitle)
                        .font(.title3.weight(.semibold))
                        .accessibilityAddTraits(.isHeader)
                    choices(preference, downloadQuality: downloads)
                    Text(footerText)
                        .font(.callout)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(nil)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                // A container of its own: without it the section's identifier is applied to every
                // element inside it, and each choice loses its own (OBSERVED on iOS and tvOS 26.5:
                // both pickers, and every tvOS choice, reported `dulcet.streaming-quality`).
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.streaming-quality")
            }
#endif
        }
    }

    @ViewBuilder
    private func choices(
        _ preference: DulcetStreamingQualityPreference?,
        downloadQuality: DulcetDownloadQuality?
    ) -> some View {
        if let preference {
#if os(iOS)
            choice(
                meteredTitle,
                identifier: "dulcet.streaming-quality.metered",
                selection: preference.metered
            ) { chosen in
                var next = preference
                next.metered = chosen
                store.setStreamingQuality(next)
            }
            choice(
                unmeteredTitle,
                identifier: "dulcet.streaming-quality.unmetered",
                selection: preference.unmetered
            ) { chosen in
                var next = preference
                next.unmetered = chosen
                store.setStreamingQuality(next)
            }
#else
            choice(
                unmeteredTitle,
                identifier: "dulcet.streaming-quality.unmetered",
                selection: preference.unmetered
            ) { chosen in
                var next = preference
                next.unmetered = chosen
                store.setStreamingQuality(next)
            }
            choice(
                meteredTitle,
                identifier: "dulcet.streaming-quality.metered",
                selection: preference.metered
            ) { chosen in
                var next = preference
                next.metered = chosen
                store.setStreamingQuality(next)
            }
#endif
        }
#if !os(tvOS)
        if let downloadQuality {
            LabeledContent(DulcetStrings.downloadQualityRow) {
                Picker(DulcetStrings.downloadQualityRow, selection: Binding(
                    get: { downloadQuality },
                    set: { store.setDownloadQuality($0) }
                )) {
                    ForEach(DulcetDownloadQuality.allCases) { quality in
                        Text(quality.label).tag(quality)
                    }
                }
                .pickerStyle(.menu)
                .labelsHidden()
                .accessibilityIdentifier("dulcet.streaming-quality.downloads")
            }
        }
#endif
    }

    @ViewBuilder
    private func choice(
        _ title: String,
        identifier: String,
        selection: DulcetStreamingQuality,
        choose: @escaping (DulcetStreamingQuality) -> Void
    ) -> some View {
#if os(tvOS)
        NavigationLink {
            DulcetTVFormPage {
                DulcetTVFormSection {
                    ForEach(DulcetStreamingQuality.allCases) { quality in
                        Button { choose(quality) } label: {
                            DulcetTVFormRowLabel(title: quality.label, trailing: quality == selection ? .checkmark : .none)
                        }
                        .accessibilityIdentifier("\(identifier).\(quality.rawValue)")
                        .accessibilityAddTraits(quality == selection ? .isSelected : [])
                    }
                }
            }
            .dulcetNavigationTitle(title, keepsTVNavigationBar: true)
        } label: { DulcetTVFormRowLabel(title: title, value: selection.label, trailing: .disclosure) }
        .accessibilityIdentifier(identifier)
#else
        LabeledContent(title) {
            Picker(title, selection: Binding(get: { selection }, set: choose)) {
                ForEach(DulcetStreamingQuality.allCases) { quality in
                    Text(quality.label).tag(quality)
                }
            }
            .pickerStyle(.menu)
            .labelsHidden()
            .accessibilityIdentifier(identifier)
        }
#endif
    }
}
#endif

#if os(macOS) || os(iOS) || os(tvOS)
/// The Crossfade section of the settings screen (§12.8): off, or one to twelve seconds.
struct DulcetCrossfadeSection: View {
    @Bindable var store: DulcetPresentationStore
    var inForm = false

    var body: some View {
        if let listening = store.listening {
#if os(tvOS)
            DulcetTVFormSection(footnote: DulcetStrings.crossfadeFootnote) {
                picker(listening.crossfadeSeconds)
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.crossfade")
#else
            if inForm {
                // The row is already labelled Crossfade; a header repeating it is redundant.
                Section {
                    picker(listening.crossfadeSeconds)
                } footer: {
                    DulcetSettingNote(DulcetStrings.crossfadeFootnote)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.crossfade")
            } else {
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    Text(DulcetStrings.crossfadeTitle)
                        .font(.title3.weight(.semibold))
                        .accessibilityAddTraits(.isHeader)
                    picker(listening.crossfadeSeconds)
                    Text(DulcetStrings.crossfadeFootnote)
                        .font(.callout)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(nil)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.crossfade")
            }
#endif
        }
    }

    static func label(_ seconds: Int) -> String {
        seconds == 0 ? DulcetStrings.crossfadeOff : DulcetStrings.crossfadeSeconds(seconds)
    }

    @ViewBuilder
    private func picker(_ selection: Int) -> some View {
#if os(tvOS)
        // A row like the two above it, naming itself. The system's menu picker shows only its value
        // on Apple TV: a lone "Off" with nothing to say what is off.
        NavigationLink {
            DulcetTVFormPage {
                DulcetTVFormSection {
                    ForEach(0...DulcetListeningPreference.maximumCrossfadeSeconds, id: \.self) { seconds in
                        Button { store.setCrossfadeSeconds(seconds) } label: {
                            DulcetTVFormRowLabel(title: Self.label(seconds), trailing: seconds == selection ? .checkmark : .none)
                        }
                        .accessibilityIdentifier("dulcet.crossfade.length.\(seconds)")
                        .accessibilityAddTraits(seconds == selection ? .isSelected : [])
                    }
                }
            }
            .dulcetNavigationTitle(DulcetStrings.crossfadeTitle, keepsTVNavigationBar: true)
        } label: { DulcetTVFormRowLabel(title: DulcetStrings.crossfadeTitle, value: Self.label(selection), trailing: .disclosure) }
        .accessibilityIdentifier("dulcet.crossfade.length")
#else
        Picker(DulcetStrings.crossfadeTitle, selection: Binding(
            get: { selection },
            set: { store.setCrossfadeSeconds($0) }
        )) {
            ForEach(0...DulcetListeningPreference.maximumCrossfadeSeconds, id: \.self) { seconds in
                Text(Self.label(seconds)).tag(seconds)
            }
        }
        .pickerStyle(.menu)
        .accessibilityIdentifier("dulcet.crossfade.length")
#endif
    }
}
#endif

#if os(macOS)
/// A pane of the Mac's Settings window.
public enum DulcetSettingsPane: String, CaseIterable, Hashable, Sendable {
    case account
    case playback
    case downloadsStorage
    case streaming
    case server
    case support
}

/// The Mac's Settings window (Dulcet > Settings…): Account, Playback, Downloads & Storage and,
/// where the App Store has something to offer, Support as the window's own panes. Each pane is a
/// toolbar item that shows itself selected; none pushes another, so the window never shows a back
/// button.
public struct DulcetSettingsView: View {
    @Bindable var store: DulcetPresentationStore
    @State private var selectedPane: DulcetSettingsPane

    public init(store: DulcetPresentationStore) {
        self.init(store: store, selectedPane: .account)
    }

    public init(store: DulcetPresentationStore, selectedPane: DulcetSettingsPane) {
        self.store = store
        _selectedPane = State(initialValue: selectedPane)
    }

    public var body: some View {
        TabView(selection: $selectedPane) {
            DulcetAccountConnectionView(store: store)
                // Saved servers and connection routes can outgrow the screen. As a native
                // Settings pane with tall content does, the pane keeps one stable height that fits
                // the screen it opens on and its grouped form scrolls inside the window. A maximum
                // alone is not enough, nor a frame alone: elsewhere on the Mac the form fixes
                // itself at its full content height, so the pane tells it the height to scroll in.
                .environment(\.dulcetSettingsPaneHeight, Self.accountPaneHeight(on: NSScreen.main))
                // Signed out it is only the sign-in form, and the window as tall as that.
                .frame(width: Self.paneWidth, height: store.hasNoAccount ? nil : Self.accountPaneHeight(on: NSScreen.main))
                .tabItem { Label(DulcetStrings.accountSection, systemImage: "person.crop.circle") }
                .tag(DulcetSettingsPane.account)
            DulcetPlaybackSettingsPage(store: store)
                .frame(width: Self.paneWidth)
                .tabItem { Label(DulcetStrings.playbackSettings, systemImage: "play.circle") }
                .tag(DulcetSettingsPane.playback)
            DulcetDownloadsStoragePage(store: store)
                .frame(width: Self.paneWidth)
                .tabItem { Label(DulcetStrings.downloadsStorage, systemImage: "arrow.down.circle") }
                .tag(DulcetSettingsPane.downloadsStorage)
            if let services = store.librarySession?.streamingServices, services.isOffered {
                DulcetStreamingServicesPage(services: services)
                    .frame(width: Self.paneWidth, height: Self.accountPaneHeight(on: NSScreen.main))
                    .tabItem { Label(DulcetStrings.streamingServices, systemImage: "music.note") }
                    .tag(DulcetSettingsPane.streaming)
            }
            if let admin = store.serverAdmin, admin.isAvailable {
                DulcetSettingsPaneFit(width: Self.paneWidth, least: DulcetMetrics.macServerPaneMinHeight, most: Self.accountPaneHeight(on: NSScreen.main)) {
                    DulcetServerAdminPage(model: admin)
                }
                    .tabItem { Label(DulcetStrings.serverSettings, systemImage: "server.rack") }
                    .tag(DulcetSettingsPane.server)
            }
            if let support = store.settingsSupport, let row = support.row {
                DulcetSupportPage(support: support)
                    .frame(width: Self.paneWidth)
                    .tabItem { Label(row.title, systemImage: row.symbol) }
                    .tag(DulcetSettingsPane.support)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .environment(store)
        .modifier(DulcetSupportRefresh(support: store.support))
        .modifier(DulcetServerAdminLook(store: store))
        .onChange(of: store.serverAdmin?.isAvailable) { _, there in
            if there != true, selectedPane == .server { selectedPane = .account }
        }
        .onChange(of: store.librarySession?.streamingServices?.isOffered) { _, there in
            if there != true, selectedPane == .streaming { selectedPane = .account }
        }
        .onChange(of: store.settingsSupport?.row) { _, row in
            // The pane goes when there is nothing left to show in it; never leave it selected.
            if row == nil, selectedPane == .support { selectedPane = .account }
        }
    }

    /// Wide enough for a labelled field and its value side by side, as System Settings panes are.
    private static let paneWidth: CGFloat = 560
    /// The Account pane's height on `screen`: the screen's visible height (below the menu bar,
    /// above the Dock) less the window's title bar and toolbar tabs and a margin for where the
    /// system places the window, between a floor that still shows a few rows and a ceiling past
    /// which a taller window would only add empty space.
    static func accountPaneHeight(on screen: NSScreen?) -> CGFloat {
        accountPaneHeight(visibleHeight: screen?.visibleFrame.height ?? 768)
    }
    static func accountPaneHeight(visibleHeight: CGFloat) -> CGFloat {
        min(accountPaneMaxHeight, max(accountPaneMinHeight, visibleHeight - windowChromeHeight - placementMargin))
    }
    /// The Settings window's title bar and toolbar tabs, measured on macOS 27 (688-point window
    /// around a 600-point pane).
    private static let windowChromeHeight: CGFloat = 88
    private static let placementMargin: CGFloat = 120
    private static let accountPaneMinHeight: CGFloat = 360
    private static let accountPaneMaxHeight: CGFloat = 720
}
#endif
