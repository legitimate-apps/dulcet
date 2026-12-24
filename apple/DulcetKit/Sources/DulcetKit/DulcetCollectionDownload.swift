#if os(iOS)
import SwiftUI

/// Shuffle, Play and Download over an album's or a playlist's songs, as Music sets them: Play wide in the
/// middle, a circle on either side.
struct DulcetSongListActions<Shuffle: View, Play: View, Download: View>: View {
    @ViewBuilder let shuffle: Shuffle
    @ViewBuilder let play: Play
    @ViewBuilder let download: Download
    /// Grows with the text, or "Play" breaks in two.
    @ScaledMetric private var playWidth = DulcetMetrics.detailHeaderPlayMaxWidth

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: DulcetSpacing.md) {
                shuffle
                play.frame(maxWidth: playWidth)
                download
            }
            VStack(spacing: DulcetSpacing.xs) {
                play
                HStack(spacing: DulcetSpacing.md) {
                    shuffle
                    download
                }
            }
        }
    }
}

/// How much of an album or a playlist is on this device.
enum DulcetCollectionDownloadState: Equatable {
    /// Some of it is not here and nothing brings it.
    case offered
    case waitingForWiFi
    case arriving(Int, of: Int)
    case here

    /// Nil where there is nothing to download. An album that comes by itself is not offered: it is on its way
    /// until it is here, unless one of its songs failed.
    init?(albumTracks tracks: [DulcetTrack], comesByItself: Bool, state: (DulcetTrack) -> DulcetDownloadState) {
        guard !tracks.isEmpty else { return nil }
        let states = tracks.map(state)
        let here = states.filter { $0 == .downloaded || $0 == .stale }.count
        if here == tracks.count {
            self = .here
        } else if states.contains(where: { $0 == .queued || $0 == .downloading }) {
            self = .arriving(here, of: tracks.count)
        } else if states.contains(.waitingForWiFi) {
            self = .waitingForWiFi
        } else {
            let failed = states.contains { $0 == .failed || $0 == .interrupted || $0 == .missingFile }
            self = comesByItself && !failed ? .arriving(here, of: tracks.count) : .offered
        }
    }

    init(playlist download: DulcetPlaylistDownload?) {
        guard let download, download.wanted else { self = .offered; return }
        if download.isComplete {
            self = .here
        } else {
            self = download.isWaitingForWiFi ? .waitingForWiFi : .arriving(download.downloadedCount, of: download.songCount)
        }
    }
}

/// The circle after Play: an arrow that downloads, a ring that fills, then a check. The ring and the check
/// open a menu, so one tap never takes music off the device. A question would stand over Play, unreadable.
struct DulcetCollectionDownloadAction: View {
    let state: DulcetCollectionDownloadState
    let identifier: String
    /// True asks not to wait for Wi-Fi.
    let download: (Bool) -> Void
    let remove: () -> Void

    var body: some View {
        Group {
            if state == .offered {
                Button { download(false) } label: { mark("arrow.down") }
            } else {
                Menu {
                    if state == .waitingForWiFi {
                        Button(DulcetStrings.downloadNow, systemImage: "arrow.down.circle") { download(true) }
                    }
                    Button(DulcetStrings.removeDownload, systemImage: "minus.circle", role: .destructive, action: remove)
                } label: {
                    switch state {
                    case .offered, .waitingForWiFi: mark("arrow.down").opacity(0.5)
                    case let .arriving(count, of: total):
                        mark("arrow.down").hidden()
                            .overlay { DulcetPlaylistDownloadRing(fraction: total == 0 ? 0 : Double(count) / Double(total), size: 20) }
                    case .here: mark("checkmark")
                    }
                }
                .menuStyle(.button)
            }
        }
        .accessibilityLabel(name)
        .buttonStyle(.bordered)
        .controlSize(.large)
        .buttonBorderShape(.circle)
        .accessibilityIdentifier(identifier)
    }

    private var name: String {
        switch state {
        case .offered: DulcetStrings.download
        case .waitingForWiFi: DulcetStrings.downloadWaitingForWiFi
        case let .arriving(count, of: total):
            total == 0 ? DulcetStrings.downloading : DulcetStrings.playlistDownloading(count, of: total)
        case .here: DulcetStrings.downloaded
        }
    }

    /// As large as Shuffle's circle: its line of text and its symbol, unseen under the mark.
    private func mark(_ symbol: String) -> some View {
        ZStack {
            Text(verbatim: " ")
            Image(systemName: "shuffle").hidden()
            Image(systemName: symbol)
        }
        .font(.body.weight(.semibold))
    }
}
#endif
