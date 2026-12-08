#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Draws its content with the playing track's live position.
///
/// The position changes twice a second while music plays, and those ticks reach only views that
/// read ``DulcetPresentationStore/playbackElapsed``. Wrapping just the time text, the progress
/// line or the lyrics in this view keeps each tick to them: the screen around them, which reads
/// the snapshot, is not drawn again.
struct DulcetLivePlaybackTime<Content: View>: View {
    let store: DulcetPresentationStore
    @ViewBuilder let content: (Duration) -> Content

    var body: some View {
        content(store.playbackElapsed)
    }
}
#endif
