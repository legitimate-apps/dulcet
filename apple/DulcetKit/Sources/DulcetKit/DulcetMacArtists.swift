#if os(macOS)
import SwiftUI

/// The artists, and beside them the page of the one chosen, as in Music.
struct DulcetMacArtistColumns: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let artists: [DulcetReaderItem]
    let title: String
    /// My Library's artists open on what the person has of them; the server's on everything there is.
    var isMyLibrary = false
    @State private var chosen: DulcetProviderItemID?
    /// The artist whose page is open. It follows the choice once the arrow keys come to rest: every page
    /// passed on the way would be read from the server.
    @State private var shown: DulcetProviderItemID?
    @State private var text = ""

    var body: some View {
        GeometryReader { geometry in
            HStack(spacing: 0) {
                list.frame(width: Self.listWidth(in: geometry.size.width, largeText: dynamicTypeSize.isAccessibilitySize))
                Divider().ignoresSafeArea()
                page.frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetNavigationTitle(title)
        .dulcetMacFind($text, title: DulcetStrings.findInArtists)
        .task(id: chosen) {
            guard let chosen, chosen != shown else { return }
            if shown != nil { try? await Task.sleep(for: .milliseconds(150)) }
            guard !Task.isCancelled else { return }
            shown = chosen
            store.sidebarMemory?.artist = chosen
        }
    }

    private var list: some View {
        ScrollViewReader { proxy in
            let found = DulcetMacTypedWords(text).find(in: artists)
            List(found, selection: $chosen) { artist in
                DulcetMacArtistRow(artist: artist) { chosen = artist.id }
                    .typeSelectEquivalent(Text(verbatim: artist.displayTitle))
                    .contextMenu { DulcetReaderItemMenuItems(item: artist) }
            }
            .listStyle(.inset)
            .dulcetMacTypingGoesToList()
            .overlay { if found.isEmpty { DulcetMacNothingFound() } }
            .scrollContentBackground(.hidden)
            .accessibilityLabel(title)
            .accessibilityIdentifier("dulcet.artists.list")
            .onAppear {
                guard chosen == nil, let left = store.sidebarMemory?.artist,
                      artists.contains(where: { $0.id == left }) else { return }
                chosen = left
                proxy.scrollTo(left, anchor: .center)
            }
        }
    }

    @ViewBuilder private var page: some View {
        if let shown, isMyLibrary, let artist = artists.first(where: { $0.id == shown }) {
            DulcetMacLibraryArtistPage(artist: artist).id(shown)
        } else if let shown {
            DulcetReaderArtistPage(id: shown, listTitle: title).id(shown)
        } else {
            DulcetStateMessage(symbol: "music.mic", title: DulcetStrings.artistsChooseOne)
        }
    }

    /// Music's width, and less of a window that has less to give.
    static func listWidth(in available: CGFloat, largeText: Bool) -> CGFloat {
        min(max(available / 3, DulcetMetrics.macArtistListMinWidth),
            largeText ? DulcetMetrics.macArtistListLargeTextWidth : DulcetMetrics.macArtistListWidth)
    }
}

private struct DulcetMacArtistRow: View {
    @ScaledMetric(relativeTo: .body) private var scaledArtworkSize = DulcetMetrics.macArtistRowArtworkSize
    let artist: DulcetReaderItem
    /// For VoiceOver's press; a click is the list's own.
    let onPress: () -> Void

    private var artworkSize: CGFloat { min(scaledArtworkSize, DulcetMetrics.macArtistRowArtworkSize * 2) }

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            DulcetArtworkView(artwork: artist.artwork, size: artworkSize, role: .artist)
                .clipShape(Circle())
            Text(artist.displayTitle).font(.body).lineLimit(1)
            Spacer(minLength: 0)
        }
        .padding(.vertical, DulcetSpacing.xs)
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(artist.displayTitle)
        .accessibilityAddTraits(.isButton)
        .accessibilityAction(.default, onPress)
        .accessibilityIdentifier("dulcet.library.artist")
    }
}
#endif
