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
    case waitingForSpace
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
        } else if states.contains(.waitingForSpace) {
            self = .waitingForSpace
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
        guard let download, download.wanted, !download.hasGivenUp else { self = .offered; return }
        if download.isComplete {
            self = .here
        } else if download.isWaitingForSpace {
            self = .waitingForSpace
        } else {
            self = download.isWaitingForWiFi ? .waitingForWiFi : .arriving(download.downloadedCount, of: download.songCount)
        }
    }
}

/// The circle after Play: an arrow that downloads, a ring that fills, then a check. The ring and the check
/// ask first, in the middle of the screen, so one tap never takes music off the device.
struct DulcetCollectionDownloadAction: View {
    let state: DulcetCollectionDownloadState
    let identifier: String
    /// True asks not to wait for Wi-Fi.
    let download: (Bool) -> Void
    let remove: () -> Void
    @State private var asks = false

    var body: some View {
        Button {
            if state == .offered { download(false) } else { asks = true }
        } label: {
            switch state {
            case .offered: mark("arrow.down")
            case .waitingForWiFi, .waitingForSpace: mark("arrow.down").opacity(0.5)
            case let .arriving(count, of: total):
                mark("arrow.down").hidden()
                    .overlay { DulcetPlaylistDownloadRing(fraction: total == 0 ? 0 : Double(count) / Double(total), size: 20) }
            case .here: mark("checkmark")
            }
        }
        .accessibilityLabel(name)
        .buttonStyle(.bordered)
        .controlSize(.large)
        .buttonBorderShape(.circle)
        .accessibilityIdentifier(identifier)
        // An alert, as Music has it: a confirmation dialog grows out of the button, over Play, and is unreadable there.
        .alert(name, isPresented: $asks) {
            if state == .waitingForWiFi {
                Button(DulcetStrings.downloadNow) { download(true) }
            } else if state == .waitingForSpace {
                Button(DulcetStrings.download) { download(false) }
            }
            Button(DulcetStrings.removeDownload, role: .destructive, action: remove)
            Button(DulcetStrings.cancel, role: .cancel) {}
        }
    }

    private var name: String {
        switch state {
        case .offered: DulcetStrings.download
        case .waitingForWiFi: DulcetStrings.downloadWaitingForWiFi
        case .waitingForSpace: DulcetStrings.downloadNotEnoughSpace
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
