import SwiftUI

/// The player's volume: the device's own on an iPhone or iPad, Dulcet's own on a Mac.
struct DulcetPlayerVolumeControl: View {
#if os(macOS)
    @Environment(DulcetPresentationStore.self) private var store
#endif

    var body: some View {
#if os(iOS)
        DulcetSystemVolumeSlider()
#elseif os(macOS)
        HStack(spacing: DulcetSpacing.xs) {
            Image(systemName: "speaker.fill").accessibilityHidden(true)
            Slider(value: Binding(get: { store.playerVolume.level }, set: { store.playerVolume.set($0) }), in: 0...1)
                .accessibilityLabel(DulcetQueueStrings.volume)
                .accessibilityValue(DulcetStrings.volumeValue(store.playerVolume.level))
                .accessibilityIdentifier("dulcet.player.volume")
            Image(systemName: "speaker.wave.3.fill").accessibilityHidden(true)
        }
        .font(.caption)
        .dulcetForeground(.secondaryTextOnWindow)
#endif
    }
}
