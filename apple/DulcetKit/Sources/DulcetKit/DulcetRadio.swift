import SwiftUI
#if canImport(UIKit)
import UIKit
#else
import AppKit
#endif

/// Create Station in a song's or an artist's menu (§29.4): plays that artist's station. Shown only
/// where the server can be asked; Apple TV has no Radio.
struct DulcetCreateStationButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let artistID: DulcetProviderItemID
    let name: String
    var onStart: () -> Void = {}

    var body: some View {
#if !os(tvOS)
        if store.librarySession?.radio != nil, store.librarySession?.isOnline != false {
            Button(DulcetStrings.radioCreateStation, systemImage: "dot.radiowaves.left.and.right") {
                onStart()
                DulcetStationStarter.shared.play(.artist(id: artistID.rawID, name: name), store: store)
            }
            .accessibilityIdentifier("dulcet.createStation")
        }
#endif
    }
}

/// Which station a queue is: an id means something only with its source ("1990" can be an artist's
/// id and a decade's).
public struct DulcetStationKey: Sendable, Hashable {
    public let source: String
    public let id: String

    public init(source: String, id: String) {
        self.source = source
        self.id = id
    }
}

/// Radio's root. Apple TV has no Radio (§29.4): the destination never reaches it there.
struct DulcetRadioRoot: View {
    var body: some View {
#if os(tvOS)
        EmptyView()
#else
        DulcetRadioView()
#endif
    }
}

#if os(macOS) || os(iOS)

// MARK: - What the Radio page shows (§29.4)

/// One station on the Radio page. `source` and `id` are the core's; the shell only hands them back.
public struct DulcetRadioStation: Sendable, Hashable, Identifiable {
    public let id: String
    /// The bare name: an artist's, a genre's, "1990s", "Your Station".
    public let title: String
    /// `you`, `unheard`, `rest`, `artist`, `genre`, `decade`, or one a later server adds.
    public let kind: String
    public let source: String
    public let artworkKey: String?
    public let artistID: String?
    /// What Up Next calls the queue: "Gorillaz Station", "Your Station".
    public let queueTitle: String

    public init(id: String, title: String, kind: String, source: String, artworkKey: String?,
                artistID: String?, queueTitle: String) {
        self.id = id
        self.title = title
        self.kind = kind
        self.source = source
        self.artworkKey = artworkKey
        self.artistID = artistID
        self.queueTitle = queueTitle
    }

    public var key: DulcetStationKey { DulcetStationKey(source: source, id: id) }

    /// Create Station: an artist's station, from the server's own where it has one.
    public static func artist(id: String, name: String) -> Self {
        Self(id: id, title: name, kind: "artist", source: "artist", artworkKey: nil, artistID: id,
             queueTitle: name.hasSuffix("Station") ? name : "\(name) Station")
    }
}

public struct DulcetRadioSection: Sendable, Hashable, Identifiable {
    /// `yours`, `artists`, `genres`, `decades`, `moreGenres`, or one a later server adds.
    public let id: String
    public let title: String
    public let stations: [DulcetRadioStation]

    public init(id: String, title: String, stations: [DulcetRadioStation]) {
        self.id = id
        self.title = title
        self.stations = stations
    }
}

/// A station's first songs, and the station the queue keeps with its place after them.
public struct DulcetRadioStart: Sendable, Hashable {
    public let tracks: [DulcetTrack]
    public let station: DulcetStationQueue

    public init(tracks: [DulcetTrack], station: DulcetStationQueue) {
        self.tracks = tracks
        self.station = station
    }
}

public enum DulcetRadioOutcome<Value: Sendable>: Sendable {
    case answered(Value)
    case failed(DulcetReaderErrorKind?)
}

/// The Radio page and a station's first songs, through the account's reader.
@MainActor public protocol DulcetRadioReading: AnyObject {
    /// What this device last read, without a request; nil when it never read one.
    func cachedRadioPage(_ completion: @escaping @MainActor ([DulcetRadioSection]?) -> Void) -> any DulcetLibraryReaderCancellable
    func radioPage(_ completion: @escaping @MainActor (DulcetRadioOutcome<[DulcetRadioSection]>) -> Void) -> any DulcetLibraryReaderCancellable
    func startStation(_ station: DulcetRadioStation, count: Int,
                      _ completion: @escaping @MainActor (DulcetRadioOutcome<DulcetRadioStart>) -> Void) -> any DulcetLibraryReaderCancellable
}

extension DulcetLibrarySession {
    var radio: (any DulcetRadioReading)? { reader as? any DulcetRadioReading }
}

// MARK: - Starting a station

/// Starts stations for the Radio page and the Create Station menus, one at a time: a second tap
/// takes over from a first that has not answered.
@MainActor @Observable
final class DulcetStationStarter {
    static let shared = DulcetStationStarter()
    /// The station whose first songs are being read.
    private(set) var startingID: DulcetStationKey?
    @ObservationIgnored private var pending: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var generation = 0
    /// The songs a station opens with; the queue asks for more with ten left.
    static let firstPage = 25

    func play(_ station: DulcetRadioStation, store: DulcetPresentationStore) {
        guard let session = store.librarySession, let radio = session.radio else { return }
        pending?.cancel()
        generation += 1
        let mine = generation
        // This tap is the latest choice; anything chosen while the page loads wins over it, and so
        // does another account or reader.
        store.notePlaybackChoice()
        let choice = store.playbackChoice
        let reader = session.readerGeneration
        let account = session.account?.providerInstanceID
        startingID = station.key
        pending = radio.startStation(station, count: Self.firstPage) { [weak self, weak store] outcome in
            guard let self, mine == self.generation else { return }
            self.startingID = nil
            self.pending = nil
            guard let store, store.playbackChoice == choice,
                  let current = store.librarySession, current.readerGeneration == reader,
                  current.account?.providerInstanceID == account else { return }
            switch outcome {
            case let .answered(start) where !start.tracks.isEmpty:
                store.playTracks(DulcetPlaybackQueueIntent(
                    tracks: start.tracks, sourceKind: .library, sourceID: nil,
                    sourceDisplayName: start.station.title, startIndex: 0, shuffle: false,
                    station: start.station))
            case .answered:
                store.librarySession?.post(DulcetStrings.radioNothingToPlay(station.queueTitle))
            case .failed:
                store.librarySession?.post(DulcetStrings.radioCouldNotStart(station.queueTitle))
            }
        }
    }

    /// The tile's answer to a tap: its station pauses or plays again, any other starts.
    func tap(_ station: DulcetRadioStation, store: DulcetPresentationStore) {
        if let player = store.snapshot.nowPlaying, player.stationID == station.key {
            store.sendPlaybackControl(player.isPlaying ? .pause : .play)
        } else {
            play(station, store: store)
        }
    }
}

// MARK: - The page

enum DulcetRadioMetrics {
    static let cornerRadius: CGFloat = 12
    /// The badge on a tile whose station is playing.
    static let badgeSize: CGFloat = 30
    /// The genres listed at the foot, two across where there is room.
    static let listColumnMinimum: CGFloat = 300
    static let listRowHeight: CGFloat = 48
    /// A tile's name at the default text size: Title 2, bold.
#if os(macOS)
    static let nameSize: CGFloat = 17
#else
    static let nameSize: CGFloat = 22
#endif
    /// The smallest a tile's name gets when its longest word would not fit across the tile.
    static let nameMinimumSize: CGFloat = 12
    /// A genre row's name at the default text size: Body.
#if os(macOS)
    static let rowNameSize: CGFloat = 13
#else
    static let rowNameSize: CGFloat = 17
#endif
    /// Room a row keeps beside its name: its two side insets, the gap and the chevron.
    static let rowChrome: CGFloat = 2 * DulcetSpacing.md + DulcetSpacing.xs + 20

    /// How wide one of the list's columns is in a page `width` wide, as the adaptive grid lays it out.
    static func listColumnWidth(_ width: CGFloat) -> CGFloat {
        let columns = max(1, ((width + DulcetSpacing.sm) / (listColumnMinimum + DulcetSpacing.sm)).rounded(.down))
        return (width - (columns - 1) * DulcetSpacing.sm) / columns
    }

    /// The size a tile's name is drawn at: its text-size size, made smaller until its longest word
    /// fits across the tile, so a name wraps between words and never inside one ("Magdale-na").
    static func nameSize(_ title: String, preferred: CGFloat, width: CGFloat, bold: Bool = true) -> CGFloat {
        let measure = { (word: String) in wordWidth(word, size: preferred, bold: bold) }
        let longest = title.split(whereSeparator: \.isWhitespace).map(String.init)
            .max { measure($0) < measure($1) } ?? title
        let measured = measure(longest)
        guard measured > width, measured > 0 else { return preferred }
        // A little under the exact fit, so rounding never pushes the word onto a second line.
        return max(nameMinimumSize, (preferred * width / measured * 0.97).rounded(.down))
    }

    static func wordWidth(_ word: String, size: CGFloat, bold: Bool = true) -> CGFloat {
#if canImport(UIKit)
        let font = UIFont.systemFont(ofSize: size, weight: bold ? .bold : .regular)
#else
        let font = NSFont.systemFont(ofSize: size, weight: bold ? .bold : .regular)
#endif
        return ceil((word as NSString).size(withAttributes: [.font: font]).width)
    }
}

struct DulcetRadioView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var sections: [DulcetRadioSection]?
    @State private var failure: DulcetReaderErrorKind??
    /// The last read found the device offline and asked only for what this device had: reconnecting
    /// the same reader reads the server then.
    @State private var waitingForNetwork = false
    @State private var reads: [any DulcetLibraryReaderCancellable] = []
    @State private var readGeneration = 0

    var body: some View {
        DulcetReaderPage(title: DulcetSidebarDestination.radio.windowTitle, sectionSpacing: 0) { width in
            content(width: width)
        }
        .refreshable { read() }
        .task(id: store.librarySession?.readerGeneration) { read() }
        .onChange(of: store.librarySession?.isOnline) { _, online in
            if online == true, failure != nil || waitingForNetwork { read() }
        }
        .onDisappear { reads.forEach { $0.cancel() }; reads = [] }
#if os(macOS)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button(DulcetStrings.homeRefresh, systemImage: "arrow.clockwise") { read() }
                    .keyboardShortcut("r", modifiers: .command)
                    .accessibilityIdentifier("dulcet.radio.refresh")
            }
        }
#endif
        .accessibilityIdentifier("dulcet.radio")
        .dulcetAccountStatusBar(serverReadFailed: failure != nil && store.librarySession?.isOnline == true)
        .environment(\.dulcetAccountMessageShown, store.readerConnectionIndicator(serverReadFailed: false) != nil)
    }

    @ViewBuilder private func content(width: CGFloat) -> some View {
        let online = store.librarySession?.isOnline != false
        if !online {
            // Stations are made on the server as they play: offline there is nothing to start.
            DulcetReaderUnavailableView(reason: .notCachedOffline, subject: .list)
        } else if let sections, !sections.isEmpty {
            ForEach(sections) { section in
                if section.id == "moreGenres" {
                    DulcetRadioList(section: section, width: width)
                } else {
                    DulcetRadioShelf(section: section, width: width)
                }
            }
        } else if sections != nil || failure != nil {
            if case let .some(.some(kind)) = failure, sections == nil {
                DulcetReaderUnavailableView(reason: .failed(kind), subject: .list)
            } else {
                Text(DulcetStrings.radioNoStations)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .frame(maxWidth: .infinity, minHeight: DulcetListenNowShelfMetrics.waitingHeight)
            }
        } else {
            ProgressView().frame(maxWidth: .infinity, minHeight: DulcetListenNowShelfMetrics.waitingHeight)
        }
    }

    /// The page as last read at once, then the server's.
    private func read() {
        reads.forEach { $0.cancel() }
        reads = []
        readGeneration += 1
        let mine = readGeneration
        waitingForNetwork = false
        guard let radio = store.librarySession?.radio else { return }
        reads.append(radio.cachedRadioPage { cached in
            guard mine == readGeneration, sections == nil, let cached else { return }
            sections = cached
        })
        guard store.librarySession?.isOnline != false else {
            waitingForNetwork = true
            return
        }
        reads.append(radio.radioPage { outcome in
            guard mine == readGeneration else { return }
            switch outcome {
            case let .answered(page):
                sections = page
                failure = nil
            case let .failed(kind):
                failure = .some(kind)
            }
        })
    }
}

/// One row of stations that scrolls sideways.
private struct DulcetRadioShelf: View {
    @Environment(\.dynamicTypeSize) private var textSize
    let section: DulcetRadioSection
    let width: CGFloat

    var body: some View {
        let tileWidth = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: textSize.isAccessibilitySize)
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Text(section.title)
                .font(.title2.bold())
                .dulcetForeground(.primaryTextOnWindow)
                .accessibilityAddTraits(.isHeader)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                    ForEach(Array(section.stations.enumerated()), id: \.element.id) { index, station in
                        DulcetRadioTile(station: station, width: tileWidth)
                            .accessibilityIdentifier("dulcet.radio.\(section.id).\(index)")
                    }
                }
                .padding(.vertical, DulcetSpacing.xs)
            }
            .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            .dulcetReleasesFarCovers()
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.radio.\(section.id)")
        .padding(.bottom, DulcetSpacing.md)
    }
}

/// A station's square: an artist's photo, or the name set large on the station's own colour.
private struct DulcetRadioTile: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var textSize
    @ScaledMetric(relativeTo: .title2) private var nameSize = DulcetRadioMetrics.nameSize
    @State private var starter = DulcetStationStarter.shared
    let station: DulcetRadioStation
    let width: CGFloat

    private var playing: DulcetNowPlaying? {
        store.snapshot.nowPlaying.flatMap { $0.stationID == station.key ? $0 : nil }
    }

    var body: some View {
        Button { starter.tap(station, store: store) } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                picture
                    .frame(width: width, height: width)
                    .clipShape(RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
                    .overlay(alignment: .bottomTrailing) { badge.padding(DulcetSpacing.xs) }
                // "Gorillaz Station" under "Gorillaz", as Music does; nothing under a name it would only repeat.
                if station.queueTitle != station.title {
                    Text(station.queueTitle)
                        .font(.subheadline)
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(textSize.isAccessibilitySize ? nil : 1)
                }
            }
            .frame(width: width, alignment: .leading)
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .accessibilityLabel(station.queueTitle)
        .accessibilityValue(playing.map { $0.isPlaying ? DulcetStrings.radioPlaying : DulcetStrings.radioPaused } ?? String())
        .accessibilityHint(playing?.isPlaying == true ? DulcetStrings.radioTapToPause : DulcetStrings.radioTapToPlay)
    }

    @ViewBuilder private var picture: some View {
        if station.kind == "artist", let key = station.artworkKey, let server = store.librarySession?.account?.providerInstanceID {
            DulcetArtworkView(
                artwork: DulcetArtwork(seed: station.id, palette: DulcetArtworkPalette.allCases[Int(DulcetRadioArt.hue(for: station) * 360) % DulcetArtworkPalette.allCases.count],
                    remoteReference: DulcetArtworkReference(serverID: server, artworkKey: key, artistID: station.artistID)),
                size: width, role: .artist, roundsCorners: false)
                .overlay(alignment: .bottomLeading) {
                    LinearGradient(colors: [.clear, .black.opacity(0.55)], startPoint: .center, endPoint: .bottom)
                        .allowsHitTesting(false)
                }
                .overlay(alignment: .bottomLeading) { name.padding(DulcetSpacing.sm) }
        } else {
            DulcetRadioArt(station: station)
                .overlay(alignment: .bottomLeading) { name.padding(DulcetSpacing.sm) }
        }
    }

    private var name: some View {
        // Sized so the longest word fits across the tile; past two lines the whole name shrinks.
        Text(station.title)
            .font(.system(size: DulcetRadioMetrics.nameSize(station.title, preferred: nameSize,
                                                            width: width - 2 * DulcetSpacing.sm), weight: .bold))
            .dulcetForeground(.primaryTextOnArtworkTint)
            .lineLimit(2)
            .minimumScaleFactor(0.5)
            .multilineTextAlignment(.leading)
            .shadow(color: .black.opacity(0.25), radius: 2, y: 1)
    }

    @ViewBuilder private var badge: some View {
        if starter.startingID == station.key {
            ProgressView()
                .tint(.white)
                .frame(width: DulcetRadioMetrics.badgeSize, height: DulcetRadioMetrics.badgeSize)
                .background(.black.opacity(0.45), in: Circle())
        } else if let playing {
            Image(systemName: playing.isPlaying ? "waveform" : "pause.fill")
                .font(.footnote.weight(.bold))
                .dulcetForeground(.labelOnAccentFill)
                .symbolEffect(.variableColor.iterative, isActive: playing.isPlaying)
                .frame(width: DulcetRadioMetrics.badgeSize, height: DulcetRadioMetrics.badgeSize)
                .background(Color.dulcetAccent, in: Circle())
                .accessibilityHidden(true)
        }
    }
}

/// The drawn art of a station that is not an artist's: its own colour, deepening to one corner,
/// with the radio mark small at the top. Each name keeps its colour on every device.
struct DulcetRadioArt: View {
    let station: DulcetRadioStation

    var body: some View {
        let hue = DulcetRadioArt.hue(for: station)
        LinearGradient(
            colors: [Color(hue: hue, saturation: 0.62, brightness: 0.86),
                     Color(hue: (hue + 0.06).truncatingRemainder(dividingBy: 1), saturation: 0.78, brightness: 0.52)],
            startPoint: .topLeading, endPoint: .bottomTrailing)
            .overlay(alignment: .topTrailing) {
                Image(systemName: symbol)
                    .font(.body.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnArtworkTint)
                    .padding(DulcetSpacing.sm)
                    .accessibilityHidden(true)
            }
    }

    private var symbol: String {
        switch station.kind {
        case "you": "heart.fill"
        case "unheard": "sparkles"
        case "rest": "arrow.forward.circle.fill"
        default: "dot.radiowaves.left.and.right"
        }
    }

    /// A hue from the name, steady across launches (Swift's own hash is not).
    static func hue(for station: DulcetRadioStation) -> Double {
        switch station.kind {
        case "you": return 0.97
        case "unheard": return 0.72
        case "rest": return 0.08
        default:
            var value: UInt32 = 2_166_136_261
            for byte in station.title.lowercased().utf8 { value = (value ^ UInt32(byte)) &* 16_777_619 }
            return Double(value % 360) / 360
        }
    }
}

/// Every other genre, A to Z, as rows at the foot of the page.
private struct DulcetRadioList: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var starter = DulcetStationStarter.shared
    @ScaledMetric(relativeTo: .body) private var rowNameSize = DulcetRadioMetrics.rowNameSize
    let section: DulcetRadioSection
    let width: CGFloat

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Text(section.title)
                .font(.title2.bold())
                .dulcetForeground(.primaryTextOnWindow)
                .accessibilityAddTraits(.isHeader)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: DulcetRadioMetrics.listColumnMinimum), spacing: DulcetSpacing.sm)],
                      spacing: DulcetSpacing.sm) {
                ForEach(Array(section.stations.enumerated()), id: \.element.id) { index, station in
                    Button { starter.tap(station, store: store) } label: {
                        HStack {
                            // Wraps between words: "Contemporary" never breaks at the largest sizes.
                            Text(station.title)
                                .font(.system(size: DulcetRadioMetrics.nameSize(
                                    station.title, preferred: rowNameSize,
                                    width: DulcetRadioMetrics.listColumnWidth(width) - DulcetRadioMetrics.rowChrome, bold: false)))
                                .dulcetForeground(.primaryTextOnWindow)
                            Spacer(minLength: DulcetSpacing.xs)
                            if starter.startingID == station.key {
                                ProgressView().controlSize(.small)
                            } else {
                                let playing = store.snapshot.nowPlaying.flatMap { $0.stationID == station.key ? $0 : nil }
                                // Apple's rows end in a chevron; a playing station shows it plays.
                                Image(systemName: playing?.isPlaying == true ? "waveform" : "chevron.forward")
                                    .font(.footnote.weight(.semibold))
                                    .dulcetForeground(playing == nil ? .secondaryTextOnControl : .accentIconOnWindow)
                                    .symbolEffect(.variableColor.iterative, isActive: playing?.isPlaying == true)
                            }
                        }
                        .padding(.horizontal, DulcetSpacing.md)
                        .frame(minHeight: DulcetRadioMetrics.listRowHeight)
                        .background(Color.dulcetControl, in: RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(station.queueTitle)
                    .accessibilityIdentifier("dulcet.radio.\(section.id).\(index)")
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.radio.\(section.id)")
        .padding(.bottom, DulcetSpacing.lg)
    }
}
#endif
