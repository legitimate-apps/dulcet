#if os(macOS)
import Observation
import SwiftUI

/// What only the server knows of a song and its file.
public struct DulcetSongFile: Sendable, Equatable {
    let bitRateKbps, sampleRateHz, bitDepth, channels: Int
    let sizeBytes: Int64
    let year: Int
    let plays: Int64
    let genre, composer, comment: String?
    let added, lastPlayed: Date?

    /// A number of 0 is one the server did not say.
    public init(bitRateKbps: Int, sampleRateHz: Int, bitDepth: Int, channels: Int, sizeBytes: Int64, year: Int, plays: Int64,
                genre: String?, composer: String?, comment: String?, added: Date?, lastPlayed: Date?) {
        self.bitRateKbps = bitRateKbps
        self.sampleRateHz = sampleRateHz
        self.bitDepth = bitDepth
        self.channels = channels
        self.sizeBytes = sizeBytes
        self.year = year
        self.plays = plays
        self.genre = genre
        self.composer = composer
        self.comment = comment
        self.added = added
        self.lastPlayed = lastPlayed
    }
}

/// The song whose Get Info is open.
@MainActor
@Observable
public final class DulcetMacSongInfo {
    var shown: DulcetTrack?
    /// Asks the server. Without one, or without an answer, nothing comes back.
    @ObservationIgnored public var read: ((DulcetProviderItemID, @escaping @MainActor (DulcetSongFile) -> Void) -> Void)?
}

struct DulcetMacSongInfoSheet: ViewModifier {
    let store: DulcetPresentationStore

    func body(content: Content) -> some View {
        content.sheet(item: Binding(get: { store.songInfo.shown }, set: { store.songInfo.shown = $0 })) { track in
            DulcetMacSongInfoView(track: track).environment(store)
        }
    }
}

/// Get Info, as in Music: open at once with what the device knows, and the server's lines when they are there.
private struct DulcetMacSongInfoView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    let track: DulcetTrack
    @State private var file: DulcetSongFile?

    private struct Line: Identifiable {
        let id: String
        let value: String
        init?(_ name: String, _ value: String?) {
            guard let value, !value.isEmpty else { return nil }
            id = name
            self.value = value
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
            HStack(spacing: DulcetSpacing.md) {
                DulcetArtworkView(artwork: track.artwork, size: DulcetMetrics.macSongInfoCover, role: .cover)
                VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                    Text(track.title).font(.title3.weight(.semibold)).lineLimit(2)
                    Text(track.artistNames.formatted(.list(type: .and, width: .narrow))).lineLimit(2)
                    if let album = track.albumTitle {
                        Text(album).lineLimit(2).dulcetForeground(.secondaryTextOnWindow)
                    }
                }
            }
            Divider()
            Grid(alignment: .leadingFirstTextBaseline, horizontalSpacing: DulcetSpacing.sm, verticalSpacing: DulcetSpacing.xs) {
                rows(song)
                Divider().padding(.vertical, DulcetSpacing.xs)
                rows(media)
            }
            HStack {
                Spacer()
                Button(DulcetStrings.playlistDone) { dismiss() }
                    .keyboardShortcut(.defaultAction)
                    .accessibilityIdentifier("dulcet.songInfo.done")
            }
        }
        .textSelection(.enabled)
        .padding(DulcetSpacing.lg)
        .frame(width: DulcetMetrics.macSongInfoWidth)
        .onExitCommand { dismiss() }
        .task { store.songInfo.read?(track.id) { file = $0 } }
    }

    private func rows(_ lines: [Line]) -> some View {
        ForEach(lines) { line in
            GridRow {
                Text(line.id).dulcetForeground(.secondaryTextOnWindow).gridColumnAlignment(.trailing)
                Text(line.value).lineLimit(4).fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .accessibilityElement(children: .combine)
        }
    }

    /// My Library keeps more of its own songs than the row this was opened from.
    private var kept: DulcetReaderItem? { store.librarySession?.myLibrary.songs.first { $0.id == track.id } }

    private var song: [Line] {
        let kept = kept
        let plays = file.map(\.plays) ?? kept?.playCount ?? 0
        return [
            Line(DulcetStrings.infoTrack, track.trackNumber.map(String.init)),
            Line(DulcetStrings.infoDisc, track.discNumber.map(String.init)),
            Line(DulcetStrings.songColumnGenre, file?.genre ?? kept?.genre),
            Line(DulcetStrings.infoYear, file.flatMap { $0.year > 0 ? String($0.year) : nil }),
            Line(DulcetStrings.infoComposer, file?.composer),
            Line(DulcetStrings.songColumnPlays, plays > 0 ? plays.formatted() : nil),
            Line(DulcetStrings.songColumnLastPlayed, (file?.lastPlayed ?? kept?.lastPlayed)?.formatted(date: .long, time: .shortened)),
            Line(DulcetStrings.infoAdded, file?.added?.formatted(date: .long, time: .shortened)),
            Line(DulcetStrings.infoComment, file?.comment),
        ].compactMap { $0 }
    }

    private var media: [Line] {
        func known(_ number: Int?) -> Int? { number.flatMap { $0 > 0 ? $0 : nil } }
        return [
            Line(DulcetStrings.infoKind, track.sourceContainer == .other ? nil : track.sourceContainer?.displayName),
            Line(DulcetStrings.songColumnTime, track.duration?.dulcetDuration),
            Line(DulcetStrings.infoSize, file.flatMap { $0.sizeBytes > 0 ? $0.sizeBytes.formatted(.byteCount(style: .file)) : nil }),
            Line(DulcetStrings.infoBitRate, known(file?.bitRateKbps).map(DulcetStrings.infoKbps)),
            Line(DulcetStrings.infoSampleRate, known(file?.sampleRateHz).map {
                Measurement(value: Double($0) / 1_000, unit: UnitFrequency.kilohertz)
                    .formatted(.measurement(width: .abbreviated, usage: .asProvided))
            }),
            Line(DulcetStrings.infoBitDepth, known(file?.bitDepth).map(DulcetStrings.infoBits)),
            Line(DulcetStrings.infoChannels, known(file?.channels).map {
                $0 == 1 ? DulcetStrings.infoMono : $0 == 2 ? DulcetStrings.infoStereo : String($0)
            }),
        ].compactMap { $0 }
    }
}
#endif
