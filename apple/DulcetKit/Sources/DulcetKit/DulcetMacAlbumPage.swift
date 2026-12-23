#if os(macOS)
import SwiftUI

/// Find in Album at the end of the toolbar, as in Music. A genre's list is read as it is scrolled, so a
/// field there would find only what has been read.
struct DulcetMacFindInAlbum: ViewModifier {
    @Binding var typed: String
    let isAlbum: Bool

    func body(content: Content) -> some View {
        if isAlbum {
            content.dulcetMacFind($typed, title: DulcetStrings.findInAlbum)
        } else {
            content
        }
    }
}

/// Under an album's last song: when it came out, how many songs it has and how long they run.
struct DulcetMacAlbumLastLine: View {
    let window: DulcetLibraryWindow
    /// False on Downloaded's view of an album, whose songs are only some of it.
    let countsWholeAlbum: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // A year alone is already under the album's name.
            if let date = window.header?.displayReleaseDate, date.count > 4, let released = window.header?.displayReleaseText {
                Text(released)
            }
            if countsWholeAlbum, !window.items.isEmpty {
                let songs = DulcetStrings.readerCount(.tracks, window.header?.songCount ?? window.total ?? window.items.count)
                let runtime = DulcetPlaylistPresentation.runtime(DulcetPlaylistPresentation.duration(of: window))
                Text(runtime.map { DulcetStrings.playlistLength(songs: songs, runtime: $0) } ?? songs)
            }
        }
        .font(.subheadline)
        .dulcetForeground(.secondaryTextOnWindow)
        .padding(.top, DulcetSpacing.lg)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("dulcet.album.last-line")
    }
}
#endif
