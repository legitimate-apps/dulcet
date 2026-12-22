import Testing
@testable import DulcetKit

/// Spec §12.5: the settings screen saves through the installed setting and shows what was saved.
@MainActor
private final class RecordingStreamingQualitySetting: DulcetStreamingQualitySetting {
    private(set) var preference: DulcetStreamingQualityPreference
    private(set) var saved: [DulcetStreamingQualityPreference] = []

    init(_ preference: DulcetStreamingQualityPreference) {
        self.preference = preference
    }

    func setPreference(_ preference: DulcetStreamingQualityPreference) {
        saved.append(preference)
        self.preference = preference
    }
}

@Test @MainActor
func aStreamingQualityChoiceIsSavedThroughTheInstalledSettingAndShown() {
    let store = DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .libraryBrowse))
    #expect(store.streamingQuality == nil, "no setting installed, no choice offered")
    store.setStreamingQuality(.init(unmetered: .kbps320, metered: .kbps96))
    #expect(store.streamingQuality == nil, "a choice without a setting goes nowhere")

    let setting = RecordingStreamingQualitySetting(.init(unmetered: .original, metered: .kbps192))
    store.streamingQualitySetting = setting
    #expect(store.streamingQuality == .init(unmetered: .original, metered: .kbps192))

    let chosen = DulcetStreamingQualityPreference(unmetered: .automatic, metered: .kbps128)
    store.setStreamingQuality(chosen)
    #expect(setting.saved == [chosen])
    #expect(store.streamingQuality == chosen)
}

@Test
func streamingQualityRawValuesAreTheCoresStoredNamesAndCapsInKbps() {
    #expect(DulcetStreamingQuality.allCases.map(\.rawValue) == ["automatic", "original", "320", "256", "192", "128", "96"])
    #expect(DulcetStreamingQuality.allCases.map(\.maxBitRateKbps) == [nil, nil, 320, 256, 192, 128, 96])
}

@MainActor
private final class RecordingDownloadQualitySetting: DulcetDownloadQualitySetting {
    private(set) var quality: DulcetDownloadQuality
    private(set) var saved: [DulcetDownloadQuality] = []

    init(_ quality: DulcetDownloadQuality) {
        self.quality = quality
    }

    func setQuality(_ quality: DulcetDownloadQuality) {
        saved.append(quality)
        self.quality = quality
    }
}

@Test @MainActor
func aDownloadQualityChoiceIsSavedThroughTheInstalledSettingAndShown() {
    let store = DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .libraryBrowse))
    #expect(store.downloadQuality == nil, "no setting installed, no Downloads choice offered")
    store.setDownloadQuality(.kbps256)
    #expect(store.downloadQuality == nil, "a choice without a setting goes nowhere")

    let setting = RecordingDownloadQualitySetting(.original)
    store.downloadQualitySetting = setting
    #expect(store.downloadQuality == .original)

    store.setDownloadQuality(.kbps256)
    #expect(setting.saved == [.kbps256])
    #expect(store.downloadQuality == .kbps256)
}

@Test
func downloadQualityOffersOriginalAndCapsWithoutAutomaticAndAudioQualityCopyMatches() {
    #expect(DulcetDownloadQuality.allCases.map(\.rawValue) == ["original", "320", "256", "192", "128", "96"])
    #expect(DulcetDownloadQuality.allCases.map(\.maxBitRateKbps) == [nil, 320, 256, 192, 128, 96])
    #expect(DulcetDownloadQuality(rawValue: "automatic") == nil)
    #expect(DulcetDownloadQuality.original.label == DulcetStreamingQuality.original.label)
    #expect(DulcetDownloadQuality.kbps256.label == DulcetStreamingQuality.kbps256.label)

    #expect(DulcetStrings.streamingQualityTitle == "Audio Quality")
    #expect(DulcetStrings.streamingQualityMetered == "Cellular Streaming")
    #expect(DulcetStrings.streamingQualityUnmetered == "Wi-Fi Streaming")
    #expect(DulcetStrings.streamingQualityStandardNetworks == "Streaming")
    #expect(DulcetStrings.streamingQualityLimitedNetworks == "Streaming on Limited Networks")
    #expect(DulcetStrings.downloadQualityRow == "Downloads")
    #expect(DulcetStrings.audioQualityDownloadsFootnote.contains("new downloads"))
    #expect(DulcetStrings.audioQualityLimitedDownloadsFootnote.contains("new downloads"))
    #expect(DulcetStrings.audioQualityAutomaticDownloadsFootnote.contains("new downloads"))
    #expect(DulcetPlaybackStrings.audioFormatBitrate(codec: "MP3", kbps: 256) == "MP3 256 kbps")
}
