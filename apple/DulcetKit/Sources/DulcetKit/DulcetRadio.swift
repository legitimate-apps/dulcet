import SwiftUI
#if canImport(UIKit)
import UIKit
#else
import AppKit
#endif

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

    /// Not a server's station: Discovery's place on the page while there is none.
    static let discoveryPlaceID = "place:discovery"

    public var key: DulcetStationKey { DulcetStationKey(source: source, id: id) }

    /// An artist's photo. Every other station is drawn, from `hue`, `backing` and `symbolName`.
    public func artwork(on server: String) -> DulcetArtwork? {
        kind == "artist" ? picture(on: server) : nil
    }

    /// What a station that is not an artist's shows in its own colour: one of its artists, or a cover. Older servers name none.
    func backing(on server: String) -> DulcetArtwork? {
        hasBacking ? picture(on: server) : nil
    }

    var hasBacking: Bool { kind != "artist" && artworkKey != nil }

    private func picture(on server: String) -> DulcetArtwork? {
        guard let artworkKey else { return nil }
        return DulcetArtwork(seed: id, palette: DulcetArtworkPalette.allCases[Int(hue * 360) % DulcetArtworkPalette.allCases.count],
            remoteReference: DulcetArtworkReference(serverID: server, artworkKey: artworkKey, artistID: artistID))
    }

    public var symbolName: String {
        switch kind {
        case "you": "heart.fill"
        case "discovery", "unheard": "sparkles"
        case "rest": "arrow.forward.circle.fill"
        default: "dot.radiowaves.left.and.right"
        }
    }

    /// A hue from the name, steady across launches (Swift's own hash is not): from teal over blue, violet and red
    /// to orange. Yellow and green are left out, which make a face look ill.
    public var hue: Double {
        switch kind {
        case "you": return 0.97
        case "discovery": return 0.61
        case "unheard": return 0.72
        case "rest": return 0.08
        case "decade":
            // Decades stand in a row, and from their names two neighbours can come out alike: each is a long step from the next.
            let turn = Double((Int(title.prefix(4)) ?? 0) / 10) * 0.382
            return (0.47 + 0.6 * turn.truncatingRemainder(dividingBy: 1)).truncatingRemainder(dividingBy: 1)
        default:
            var value: UInt32 = 2_166_136_261
            for byte in title.lowercased().utf8 { value = (value ^ UInt32(byte)) &* 16_777_619 }
            return (0.47 + 0.6 * Double(value % 360) / 360).truncatingRemainder(dividingBy: 1)
        }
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

/// Starts stations for the Radio page and Create Station, one at a time: a second tap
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

    /// [first] opens the station, for one made from a song.
    func play(_ station: DulcetRadioStation, first: DulcetTrack? = nil, store: DulcetPresentationStore) {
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
                let tracks = first.map { song in [song] + start.tracks.filter { $0.id != song.id } } ?? start.tracks
                DulcetUIProofMarkers.record("station-play:" + tracks.map { $0.id.rawID }.joined(separator: ","))
                store.playTracks(DulcetPlaybackQueueIntent(
                    tracks: tracks, sourceKind: .library, sourceID: nil,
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
#if os(tvOS)
    static let badgeSize: CGFloat = 44
#else
    static let badgeSize: CGFloat = 30
#endif
    /// The genres listed at the foot, two across on a phone, and how many rows of them there are before Show All.
#if os(tvOS)
    static let listColumnMinimum: CGFloat = 400
    static let listRowHeight: CGFloat = 100
    static let listRows = 4
#elseif os(macOS)
    static let listColumnMinimum = DulcetMetrics.macPlaceMinimumWidth
    static let listRowHeight = DulcetMetrics.macPlaceHeight
    static let listRows = 4
#else
    static let listColumnMinimum: CGFloat = 160
    static let listRowHeight: CGFloat = 56
    static let listRows = 6
#endif
    /// A tile's name at the default text size: Title 2, bold.
#if os(macOS)
    static let nameSize: CGFloat = 17
#elseif os(tvOS)
    static let nameSize: CGFloat = 36
#else
    static let nameSize: CGFloat = 22
#endif
    /// The smallest a tile's name gets when its longest word would not fit across the tile.
    static let nameMinimumSize: CGFloat = 12
    /// A genre row's name at the default text size: Subheadline, two lines beside the picture.
#if os(macOS)
    static let rowNameSize: CGFloat = 13
#elseif os(tvOS)
    static let rowNameSize: CGFloat = 29
#else
    static let rowNameSize: CGFloat = 15
#endif
    /// Room a row keeps beside its name: the picture and the name's two side insets.
    static let rowChrome: CGFloat = listRowHeight + 2 * DulcetSpacing.xs

    /// How many columns the list has in a page `width` wide; a name set large gets the whole width.
    static func listColumns(_ width: CGFloat, largeText: Bool) -> Int {
        largeText ? 1 : max(1, Int((width + DulcetSpacing.sm) / (listColumnMinimum + DulcetSpacing.sm)))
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
    @State private var page = DulcetRadioPageModel()

    var body: some View {
        DulcetReaderPage(title: DulcetSidebarDestination.radio.windowTitle, sectionSpacing: 0, titleHeadsPage: true) { width in
            content(width: width)
        }
        .refreshable { page.read(in: store.librarySession) }
        .task(id: store.librarySession?.readerGeneration) { page.read(in: store.librarySession) }
        .task(id: store.librarySession?.readerGeneration) { await store.librarySession?.streamingServices?.refresh() }
        .onChange(of: store.librarySession?.isOnline) { _, online in
            if online == true { page.readAgain(in: store.librarySession) }
        }
        .onChange(of: store.librarySession?.answeredReconnects) { _, _ in
            page.readAgain(in: store.librarySession)
            Task { await store.librarySession?.streamingServices?.refresh() }
        }
        .task(id: store.librarySession?.streamingServices?.isArriving) {
            guard store.librarySession?.streamingServices?.isArriving == true else { return }
            // Its first songs are found within seconds as a rule, and Discovery comes with them.
            for wait in [8, 15, 30, 60, 60] {
                guard (try? await Task.sleep(for: .seconds(wait))) != nil else { return }
                page.read(in: store.librarySession)
            }
        }
        .onDisappear { page.close(in: store.librarySession) }
        .dulcetMacRefresh { page.read(in: store.librarySession) }
        .accessibilityIdentifier("dulcet.radio")
        .dulcetPageStatus {
            DulcetReaderAccountBanner(style: .page, serverReadFailed: page.failure != nil && store.librarySession?.isOnline == true)
        }
        .environment(\.dulcetAccountMessageShown, store.readerConnectionIndicator(serverReadFailed: false) != nil)
    }

    /// Discovery plays songs of streaming services alone, so the server has none for whoever connected no service. Its
    /// place says so, and leads there; once one is connected it waits there for Discovery's first songs.
    private func withDiscovery(_ sections: [DulcetRadioSection]) -> [DulcetRadioSection] {
        guard let services = store.librarySession?.streamingServices, services.isOffered, !services.canPlay || services.isArriving,
              !sections.contains(where: { $0.stations.contains { $0.kind == "discovery" } }) else { return sections }
        let place = DulcetRadioStation(id: DulcetRadioStation.discoveryPlaceID, title: DulcetStrings.radioDiscovery, kind: "discovery", source: String(), artworkKey: nil, artistID: nil,
                                         queueTitle: DulcetStrings.radioDiscovery)
        var sections = sections
        if let first = sections.first, first.id == "yours" {
            var stations = first.stations
            stations.insert(place, at: min(1, stations.count))
            sections[0] = DulcetRadioSection(id: first.id, title: first.title, stations: stations)
        } else {
            sections.insert(DulcetRadioSection(id: "yours", title: DulcetStrings.radioMadeForYou, stations: [place]), at: 0)
        }
        return sections
    }

    @ViewBuilder private func content(width: CGFloat) -> some View {
        let online = store.librarySession?.isOnline != false
        if !online {
            // Stations are made on the server as they play: offline there is nothing to start.
            DulcetReaderUnavailableView(reason: .notCachedOffline, subject: .list)
        } else if let sections = page.sections, !sections.isEmpty {
            ForEach(withDiscovery(sections)) { section in
                if section.id == "moreGenres" {
                    DulcetRadioList(section: section, width: width)
                } else {
                    DulcetRadioShelf(section: section, width: width)
                }
            }
        } else if page.sections != nil || page.failure != nil {
            if case let .some(.some(kind)) = page.failure, page.sections == nil {
                DulcetReaderUnavailableView(reason: .failed(kind), subject: .list)
            } else {
                DulcetStateMessage(symbol: DulcetSidebarDestination.radio.symbolName, title: DulcetStrings.radioNoStations)
                    .embeddedInScrollingPage()
            }
        } else {
            ProgressView().frame(maxWidth: .infinity, minHeight: DulcetListenNowShelfMetrics.waitingHeight)
        }
    }
}

/// The Radio page's stations: as last read at once, then the server's.
@MainActor
@Observable
public final class DulcetRadioPageModel {
    public private(set) var sections: [DulcetRadioSection]?
    private(set) var failure: DulcetReaderErrorKind??
    /// The last read found the device offline and asked only for what this device had: reconnecting
    /// the same reader reads the server then.
    @ObservationIgnored private var waitingForNetwork = false
    @ObservationIgnored private var reads: [any DulcetLibraryReaderCancellable] = []
    @ObservationIgnored private var generation = 0

    public init() {}

    /// No list has come, and the last try to read one failed.
    public var hasFailed: Bool { sections == nil && failure != nil }

    public func read(in session: DulcetLibrarySession?) {
        stop()
        let mine = generation
        guard let session, let radio = session.radio else { return }
        reads.append(radio.cachedRadioPage { [weak self] cached in
            guard let self, mine == generation, sections == nil, let cached else { return }
            sections = cached
        })
        guard session.isOnline else {
            waitingForNetwork = true
            return
        }
        let answers = session.answeredReconnects
        reads.append(radio.radioPage { [weak self, weak session] outcome in
            guard let self, mine == generation else { return }
            switch outcome {
            case let .answered(page):
                sections = page
                failure = nil
                session?.noteSurfaceAnswered(.radio)
            case let .failed(kind):
                failure = .some(kind)
                if kind?.isRefusedSignIn == true { session?.onSignInRefused?() }
                guard let session, kind?.isTransportFailure == true else { return }
                // A window that reopens on Radio reads before its reader is connected. The answer that
                // connected it may already be here, and no other would bring the page back.
                if session.answeredReconnects != answers {
                    read(in: session)
                } else {
                    session.noteSurfaceTransportFailure(from: .radio)
                }
            }
        })
    }

    /// The server can be asked again: only a page that is missing its answer does.
    public func readAgain(in session: DulcetLibrarySession?) {
        if failure != nil || waitingForNetwork { read(in: session) }
    }

    public func close(in session: DulcetLibrarySession?) {
        stop()
        session?.forgetSurface(.radio)
    }

    private func stop() {
        generation += 1
        reads.forEach { $0.cancel() }
        reads = []
        waitingForNetwork = false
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
                        Group {
                            if station.id == DulcetRadioStation.discoveryPlaceID {
                                DulcetDiscoveryPlace(station: station, width: tileWidth)
                            } else {
                                DulcetRadioTile(station: station, width: tileWidth)
                            }
                        }
                        .accessibilityIdentifier("dulcet.radio.\(section.id).\(index)")
                    }
                }
                .padding(.vertical, DulcetSpacing.xs)
            }
            .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            .dulcetReleasesFarCovers()
#if os(tvOS)
            .focusSection()
#endif
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.radio.\(section.id)")
        .padding(.bottom, DulcetSpacing.md)
    }
}

/// Discovery's place while no streaming service is connected: outlined in dots, as what isn't there yet.
private struct DulcetDiscoveryPlace: View {
    @Environment(DulcetPresentationStore.self) private var store
    @ScaledMetric(relativeTo: .title2) private var nameSize = DulcetRadioMetrics.nameSize
    let station: DulcetRadioStation
    let width: CGFloat

    private var isWaiting: Bool { store.librarySession?.streamingServices?.canPlay == true }

    /// So that the last dot is as far from the first as from the one before it.
    private var dotSpacing: CGFloat {
        let side = width - DulcetMetrics.outlineDotSize, corner = DulcetRadioMetrics.cornerRadius - DulcetMetrics.outlineDotSize / 2
        let around = 4 * (side - 2 * corner) + 2 * .pi * corner
        return around / (around / DulcetMetrics.outlineDotSpacing).rounded() - 0.01
    }

    var body: some View {
        Button { store.serviceHint.connect() } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                HStack {
                    Spacer()
                    if isWaiting {
                        ProgressView().controlSize(.small)
                    } else {
                        Image(systemName: station.symbolName)
                            .font(.body.weight(.semibold))
                            .dulcetForeground(.accentIconOnWindow)
                            .accessibilityHidden(true)
                    }
                }
                Spacer(minLength: 0)
                Text(station.title)
                    .font(.system(size: DulcetRadioMetrics.nameSize(station.title, preferred: nameSize, width: width - 2 * DulcetSpacing.sm), weight: .bold))
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(1)
                    .minimumScaleFactor(0.5)
                if !isWaiting {
                    Text(DulcetStrings.streamingConnectAny)
                        .font(.footnote)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .minimumScaleFactor(0.6)
                        .multilineTextAlignment(.leading)
                }
            }
            .padding(DulcetSpacing.sm)
            .frame(width: width, height: width)
            .overlay {
                RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .circular)
                    .inset(by: DulcetMetrics.outlineDotSize / 2)
                    .stroke(.tint, style: StrokeStyle(lineWidth: DulcetMetrics.outlineDotSize, lineCap: .round, dash: [0.01, dotSpacing]))
            }
#if os(tvOS)
            // The remote's focus lifts the whole place, as it does a station; on nothing it would lift the symbol.
            .background(Color.dulcetWindow, in: RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
            .clipShape(RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
            .dulcetTVArtworkFocusEffect(cornerRadius: DulcetRadioMetrics.cornerRadius)
#endif
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .disabled(isWaiting)
        .accessibilityElement(children: .combine)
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

    private var artistRoute: DulcetReaderRoute? {
        guard let artistID = station.artistID, let provider = store.librarySession?.account?.providerInstanceID else { return nil }
        return .artist(DulcetProviderItemID(providerInstanceID: provider, rawID: artistID))
    }

    var body: some View {
        Button { starter.tap(station, store: store) } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                picture
                    .frame(width: width, height: width)
                    .clipShape(RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
                    .overlay(alignment: .topLeading) { badge.padding(DulcetSpacing.xs) }
                    .dulcetTVArtworkFocusEffect()
                // "Gorillaz Station" under "Gorillaz", as Music does; nothing under a name it would only repeat.
                if station.queueTitle != station.title {
                    Text(station.queueTitle)
                        .font(.subheadline)
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(textSize.isAccessibilitySize ? nil : 1)
                        .dulcetTVClearsLiftedArtwork(width: width)
                }
            }
            .frame(width: width, alignment: .leading)
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle(hover: .lift)
#if os(tvOS)
        .modifier(DulcetTVPlayKey(target: nil) { starter.tap(station, store: store) })
        .dulcetTakesFocusOnReturn(to: artistRoute)
#endif
        .accessibilityLabel(station.queueTitle)
        .accessibilityValue(playing.map { $0.isPlaying ? DulcetStrings.radioPlaying : DulcetStrings.radioPaused } ?? String())
        .accessibilityHint(playing?.isPlaying == true ? DulcetStrings.radioTapToPause : DulcetStrings.radioTapToPlay)
#if os(macOS) || os(tvOS)
        .contextMenu {
            Button(playing?.isPlaying == true ? DulcetStrings.pause : DulcetStrings.play,
                   systemImage: playing?.isPlaying == true ? "pause" : "play") { starter.tap(station, store: store) }
            if let artistID = station.artistID, let provider = store.librarySession?.account?.providerInstanceID {
                Button(DulcetStrings.goToArtist, systemImage: "music.mic") {
                    store.showArtist(DulcetProviderItemID(providerInstanceID: provider, rawID: artistID))
                }
            }
        }
#endif
    }

    @ViewBuilder private var picture: some View {
        if let server = store.librarySession?.account?.providerInstanceID, let artwork = station.artwork(on: server) {
            DulcetArtworkView(artwork: artwork, size: width, role: .artist, roundsCorners: false)
                .overlay(alignment: .bottomLeading) {
                    LinearGradient(colors: [.clear, .black.opacity(0.55)], startPoint: .center, endPoint: .bottom)
                        .allowsHitTesting(false)
                }
                .overlay(alignment: .bottomLeading) { name.padding(DulcetSpacing.sm) }
        } else {
            DulcetRadioArt(station: station, width: width)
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

/// The drawn art of a station that is not an artist's: its own colour, deepening to one corner, with one of its
/// artists in that colour, or its mark small at the top. Each name keeps its colour on every device.
struct DulcetRadioArt: View {
    @Environment(DulcetPresentationStore.self) private var store
    let station: DulcetRadioStation
    let width: CGFloat

    var body: some View {
        let hue = station.hue
        let deep = Color(hue: (hue + 0.04).truncatingRemainder(dividingBy: 1), saturation: 0.95, brightness: 0.17)
        LinearGradient(
            colors: [Color(hue: hue, saturation: 0.62, brightness: 0.86),
                     Color(hue: (hue + 0.06).truncatingRemainder(dividingBy: 1), saturation: 0.78, brightness: 0.52)],
            startPoint: .topLeading, endPoint: .bottomTrailing)
            .overlay {
                if let server = store.librarySession?.account?.providerInstanceID, let backing = station.backing(on: server) {
                    DulcetArtworkView(artwork: backing, size: width, role: .photo, roundsCorners: false)
                        .grayscale(1)
                        .contrast(1.08)
                        .blendMode(.luminosity)
                    // Shadows in the colour too, instead of black.
                    deep.opacity(0.8).blendMode(.screen)
                    // And the light: a photo on white would lose its square's edge.
                    Color(hue: hue, saturation: 0.34, brightness: 1).blendMode(.multiply)
                    // Where the name is, whatever the picture has there.
                    LinearGradient(colors: [.clear, deep.opacity(0.8)], startPoint: .center, endPoint: .bottom)
                }
            }
            .compositingGroup()
            .overlay(alignment: .topTrailing) {
                if !station.hasBacking {
                    Image(systemName: station.symbolName)
                        .font(.body.weight(.semibold))
                        .dulcetForeground(.secondaryTextOnArtworkTint)
                        .padding(DulcetSpacing.sm)
                        .accessibilityHidden(true)
                }
            }
    }
}

/// The other genres at the foot of the page: those the library has most of, and behind Show All the rest below them, A to Z.
private struct DulcetRadioList: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var textSize
    @State private var starter = DulcetStationStarter.shared
    @State private var showsAll = false
    @ScaledMetric(relativeTo: .subheadline) private var rowNameSize = DulcetRadioMetrics.rowNameSize
    let section: DulcetRadioSection
    let width: CGFloat

    var body: some View {
        let columns = DulcetRadioMetrics.listColumns(width, largeText: textSize.isAccessibilitySize)
#if os(tvOS)
        // The bar behind the focused row is wider than the row, and stays clear of the next picture.
        let gap = DulcetSpacing.xl
#else
        let gap = DulcetSpacing.sm
#endif
        let columnWidth = (width - CGFloat(columns - 1) * gap) / CGFloat(columns)
        let first = columns * DulcetRadioMetrics.listRows
        // A last row or two is not worth a button.
        let cuts = !showsAll && section.stations.count > first + 2 * columns
        let stations = section.stations.count <= first + 2 * columns ? section.stations
            : section.stations.prefix(first) + (cuts ? [] : section.stations.dropFirst(first)
                .sorted { $0.title.localizedStandardCompare($1.title) == .orderedAscending })
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Text(section.title)
                .font(.title2.bold())
                .dulcetForeground(.primaryTextOnWindow)
                .accessibilityAddTraits(.isHeader)
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: gap), count: columns), spacing: DulcetSpacing.sm) {
                ForEach(Array(stations.enumerated()), id: \.element.id) { index, station in
                    Button { starter.tap(station, store: store) } label: { row(station, width: columnWidth) }
#if os(tvOS)
                        .buttonStyle(DulcetTVFocusedRowButtonStyle())
                        .modifier(DulcetTVPlayKey(target: nil) { starter.tap(station, store: store) })
#else
                        .buttonStyle(.plain)
#endif
                        .accessibilityLabel(station.queueTitle)
                        .accessibilityIdentifier("dulcet.radio.\(section.id).\(index)")
                }
            }
            if cuts {
                Button(DulcetStrings.filterShowAll) { showsAll = true }
#if !os(tvOS)
                    .buttonStyle(.plain)
                    .dulcetForeground(.accentTextOnWindow)
                    .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                    .contentShape(Rectangle())
#endif
                    .accessibilityIdentifier("dulcet.radio.\(section.id).all")
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.radio.\(section.id)")
        .padding(.bottom, DulcetSpacing.lg)
    }

    private func row(_ station: DulcetRadioStation, width: CGFloat) -> some View {
        let height = DulcetRadioMetrics.listRowHeight
        let playing = store.snapshot.nowPlaying.flatMap { $0.stationID == station.key ? $0 : nil }
        return HStack(spacing: 0) {
            DulcetRadioArt(station: station, width: height)
                .frame(width: height)
                .clipped()
#if !os(iOS)
                // No card behind the row here, so the picture is round on its own.
                .clipShape(RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
#endif
                .overlay {
                    if starter.startingID == station.key {
                        ProgressView().tint(.white)
                    } else if let playing {
                        Image(systemName: playing.isPlaying ? "waveform" : "pause.fill")
                            .font(.footnote.weight(.bold))
                            .dulcetForeground(.labelOnAccentFill)
                            .symbolEffect(.variableColor.iterative, isActive: playing.isPlaying)
                            .frame(width: DulcetRadioMetrics.badgeSize, height: DulcetRadioMetrics.badgeSize)
                            .background(Color.dulcetAccent, in: Circle())
                    }
                }
            // Wraps between words: "Contemporary" never breaks.
            Text(station.title)
                .font(.system(size: DulcetRadioMetrics.nameSize(station.title, preferred: rowNameSize,
                                                                width: width - DulcetRadioMetrics.rowChrome), weight: .semibold))
                .dulcetForeground(.primaryTextOnWindow)
                .lineLimit(textSize.isAccessibilitySize ? nil : 2)
                .minimumScaleFactor(0.8)
                .multilineTextAlignment(.leading)
                .padding(.horizontal, DulcetSpacing.xs)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(minHeight: height)
#if os(iOS)
        .background(Color.dulcetControl)
#endif
        .clipShape(RoundedRectangle(cornerRadius: DulcetRadioMetrics.cornerRadius, style: .continuous))
        .contentShape(Rectangle())
    }
}
