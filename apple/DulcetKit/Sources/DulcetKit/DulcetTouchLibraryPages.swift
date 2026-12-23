#if os(iOS)
import SwiftUI

/// Play and Shuffle over a list of songs or albums: grey, and as wide as each other, as Music has them.
struct DulcetListPlayActions: View {
    let identifier: String
    var isEnabled = true
    let play: () -> Void
    let shuffle: () -> Void

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: DulcetSpacing.sm) { buttons }
            VStack(spacing: DulcetSpacing.xs) { buttons }
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .tint(.primary)
        .disabled(!isEnabled)
        .frame(maxWidth: DulcetMetrics.listActionsMaxWidth)
    }

    @ViewBuilder private var buttons: some View {
        button(DulcetStrings.play, systemImage: "play.fill", action: play)
            .accessibilityIdentifier("\(identifier).play")
        button(DulcetStrings.shuffle, systemImage: "shuffle", action: shuffle)
            .accessibilityIdentifier("\(identifier).shuffleAll")
    }

    private func button(_ title: String, systemImage: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: systemImage)
                .labelStyle(DulcetDetailHeaderLabelStyle())
                .fontWeight(.semibold)
                .lineLimit(1)
                .frame(maxWidth: .infinity)
        }
    }
}

/// Library › Downloaded on iPhone and iPad: a row each for the playlists, artists and songs on this
/// device, then its albums, as Music's Downloaded is laid out.
struct DulcetDownloadedRoot: View {
    var body: some View {
        DulcetReaderScreen(query: .downloadedAlbums) { albums in
            DulcetReaderScreen(query: .downloaded) { songs in
                GeometryReader { geometry in
                    List {
                        if isEmpty(songs.window) {
                            let state = DulcetDownloadedPage.emptyState
                            DulcetStateMessage(symbol: state.systemImage, title: state.title, message: state.hint)
                                .embeddedInScrollingPage()
                                .dulcetHideListRowSeparator()
                        } else {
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
        row(.songs, symbol: DulcetMyLibrarySection.songs.symbolName)
        if albums.window?.hasContent == true {
            Section {
                // An album opened here shows what is downloaded of it, as Music's Downloaded does.
                DulcetReaderGrid(model: albums, width: width, opens: { .downloadedAlbum($0.id) })
                    .dulcetHideListRowSeparator()
            } header: {
                Text(DulcetDownloadedSection.albums.title)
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
