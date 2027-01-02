#if os(iOS)
import SwiftUI

/// Play and Shuffle over a list of songs or albums: grey, and as wide as each other, as Music has them.
struct DulcetListPlayActions: View {
    let identifier: String
    var shuffleName = "shuffleAll"
    var isEnabled = true
    /// Its own music is playing: Play reads Pause.
    var isPlaying = false
    let play: () -> Void
    let shuffle: () -> Void

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: DulcetSpacing.sm) { buttons(keepsWords: true) }
            VStack(spacing: DulcetSpacing.xs) { buttons(keepsWords: false) }
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .tint(.secondary)
        .disabled(!isEnabled)
        .frame(maxWidth: DulcetMetrics.listActionsMaxWidth)
    }

    /// Side by side no word is cut: the longer one takes more of the width, and the two stand in a column when that isn't enough.
    @ViewBuilder private func buttons(keepsWords: Bool) -> some View {
        button(isPlaying ? DulcetStrings.pause : DulcetStrings.play, systemImage: isPlaying ? "pause.fill" : "play.fill",
               keepsWords: keepsWords, action: play)
            .accessibilityIdentifier("\(identifier).play")
        button(DulcetStrings.shuffle, systemImage: "shuffle", keepsWords: keepsWords, action: shuffle)
            .accessibilityIdentifier("\(identifier).\(shuffleName)")
    }

    private func button(_ title: String, systemImage: String, keepsWords: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: systemImage)
                .labelStyle(DulcetDetailHeaderLabelStyle())
                .fontWeight(.semibold)
                .dulcetForeground(isEnabled ? .primaryTextOnWindow : .secondaryTextOnWindow)
                .lineLimit(1)
                .fixedSize(horizontal: keepsWords, vertical: false)
                .frame(maxWidth: .infinity)
        }
    }
}

/// The top of the page of an artist without a photo, as Music's: a circle, the name under it, and grey
/// Play and Shuffle, on the page's own colour.
struct DulcetArtistPlainHeader: View {
    let title: String
    let metadata: String?
    let artwork: DulcetArtwork
    let barBottom: CGFloat
    let actions: DulcetListPlayActions

    var body: some View {
        VStack(spacing: DulcetSpacing.xs) {
            DulcetArtworkView(artwork: artwork, size: DulcetMetrics.artistPlainArtworkSize, role: .artist)
                .clipShape(Circle())
                .accessibilityHidden(true)
            Text(title)
                .font(.title.weight(.bold))
                .dulcetForeground(.primaryTextOnWindow)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("dulcet.artist.title")
                .dulcetDetailTitleMarker()
            if let metadata, !metadata.isEmpty {
                Text(metadata)
                    .font(.subheadline)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
            actions
                .padding(.top, DulcetSpacing.xs)
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, DulcetSpacing.md)
        .padding(.top, barBottom)
        .padding(.bottom, DulcetSpacing.xs)
    }
}

/// Library › Downloaded on iPhone and iPad: a row each for the playlists, artists and songs on this
/// device, then its albums, as Music's Downloaded is laid out.
struct DulcetDownloadedRoot: View {
    @Environment(DulcetPresentationStore.self) private var store
    private var lacksSpace: Bool { store.downloadsLackSpace }

    var body: some View {
        DulcetReaderScreen(query: .downloadedAlbumsRecent) { albums in
            DulcetReaderScreen(query: .downloaded) { songs in
                GeometryReader { geometry in
                    List {
                        if store.hasStoppedDownloads {
                            DulcetDownloadButton(action: store.retryStoppedDownloads)
                                .accessibilityIdentifier("dulcet.downloaded.retry")
                                .dulcetHideListRowSeparator()
                        }
                        // The songs' list has a filter of its own; the albums tell whether anything is here.
                        if isEmpty(songs.window), isEmpty(albums.window) {
                            let state = DulcetDownloadedPage.emptyState(lacksSpace: lacksSpace)
                            DulcetStateMessage(symbol: state.systemImage, title: state.title, message: state.hint)
                                .embeddedInList(pageHeight: geometry.size.height)
                                .dulcetHideListRowSeparator()
                        } else {
                            if lacksSpace { DulcetNotEnoughSpaceLine().dulcetHideListRowSeparator() }
                            content(albums, width: geometry.size.width)
                        }
                    }
                    .listStyle(.plain)
                    .modifier(DulcetSystemScrollChrome())
                }
            }
        }
        .dulcetNavigationTitle(DulcetStrings.libraryDownloaded)
    }

    @ViewBuilder private func content(_ albums: DulcetLibraryWindowModel, width: CGFloat) -> some View {
        row(.playlists, symbol: DulcetMyLibrarySection.playlists.symbolName)
        row(.artists, symbol: DulcetMyLibrarySection.artists.symbolName)
        row(.albums, symbol: DulcetMyLibrarySection.albums.symbolName)
        row(.songs, symbol: DulcetMyLibrarySection.songs.symbolName)
        if albums.window?.hasContent == true {
            Section {
                // An album opened here shows what is downloaded of it, as Music's Downloaded does.
                DulcetReaderGrid(model: albums, width: width, tileSubtitle: \.artistName, opens: { .downloadedAlbum($0.id) })
                    .dulcetHideListRowSeparator()
            } header: {
                Text(DulcetStrings.recentlyDownloaded)
                    .font(.title2.bold())
                    .dulcetForeground(.primaryTextOnWindow)
                    .textCase(nil)
            }
        }
    }

    private func row(_ section: DulcetDownloadedSection, symbol: String) -> some View {
        DulcetReaderNavigationLink(title: section.title, symbol: symbol, route: .downloadedSection(section),
            identifier: "dulcet.downloaded.section.\(section.rawValue)")
    }

    private func isEmpty(_ window: DulcetLibraryWindow?) -> Bool {
        guard let window else { return false }
        return window.items.isEmpty && window.freshness != .loading && window.itemsState != .loading
    }
}

/// The downloaded songs, artists, playlists or albums.
struct DulcetDownloadedSectionPage: View {
    let section: DulcetDownloadedSection

    var body: some View {
        if section == .songs {
            DulcetLibrarySongsPage(downloaded: true)
        } else {
            DulcetReaderListPage(title: section.title) { width in
                DulcetDownloadedCollection(section: section, width: width)
            }
        }
    }
}
#endif
