#if os(iOS) || os(macOS)
import CryptoKit
import Observation
import SwiftUI
// The system's session isn't marked as safe to hand on, and the page hands it only to the one task that uses it.
@preconcurrency import Translation

// Translated lyrics (spec §18.4). The system translates on the device, from iOS 18 and macOS 15; nothing of a
// song's words leaves it. Below that, and for lyrics in a language the listener has, nothing shows.

/// A translation by the line it belongs to: the same words are sung more than once and translated once.
typealias DulcetLyricsTranslated = [String: String]

/// The translation of the song on the lyrics page.
@MainActor
@Observable
final class DulcetLyricsTranslation {
    enum Offer: Equatable {
        case none
        /// The system can translate this song. It asks for the languages first when they aren't on the device.
        case ready(needsDownload: Bool)
    }

    private(set) var offer = Offer.none
    /// All lines at once, so the page moves once.
    private(set) var translated: DulcetLyricsTranslated?
    private(set) var isTranslating = false
    /// What the system's translator is asked for next; a new value is a new request.
    private(set) var request: Request?
    /// The choice, which stays for the next song.
    var isOn: Bool {
        didSet { UserDefaults.standard.set(isOn, forKey: Self.key) }
    }

    struct Request: Equatable {
        let id: Int
        let song: Song
        let origin: Origin
    }

    enum Origin {
        /// The listener's tap: when it comes to nothing, the button is as before it.
        case tap
        /// The choice made for an earlier song. It outlives a failure, which is tried once more.
        case choice, secondTry
    }

    struct Song: Equatable, Sendable {
        let reading: DulcetLyricsLanguage.Reading
        let target: Locale.Language
        let file: String
    }

    /// The lines part for the translation, around the sung one.
    static let arrival = Animation.spring(duration: 0.4, bounce: 0)
    /// Off with Reduce Motion.
    @ObservationIgnored var movesGently = true

    private static let key = "dulcet.lyrics.translation"
    /// The pairs of languages this device has translated between. Without a network, right after a start, the system
    /// can call a pair it has "supported" only.
    private static let knownKey = "dulcet.lyrics.translation.languages"
    @ObservationIgnored private var song: Song?
    @ObservationIgnored private var files: DulcetPageFiles?
    @ObservationIgnored private var requests = 0

    init() { isOn = UserDefaults.standard.bool(forKey: Self.key) }

    /// Whether the page's button stands selected: on, and this song is or is being translated.
    var isShowing: Bool { isOn && (translated != nil || isTranslating) }

    /// What stands under a line.
    func line(under text: String) -> String? {
        guard isOn, let found = translated?[text.trimmingCharacters(in: .whitespacesAndNewlines)],
              DulcetLyricsLanguage.isWorthShowing(found, under: text) else { return nil }
        return found
    }

    /// The lyrics on the page changed.
    func show(_ document: DulcetLyricsDocument?, account: DulcetLibraryReaderAccount?, files: DulcetPageFiles?) async {
        guard #available(iOS 18.0, macOS 15.0, *) else { return }
        let own = Locale.preferredLanguages.map { Locale.Language(identifier: $0) }
        guard let document, let account, let target = own.first else {
            clear()
            return
        }
        let reading = await Self.read(document, own: own)
        guard !Task.isCancelled else { return }
        guard let reading else {
            clear()
            return
        }
        let found = Song(reading: reading, target: target, file: Self.file(reading, target, account))
        // The live answer to the same lyrics that were stored.
        guard found != song else { return }
        clear()
        song = found
        self.files = files
        if let saved = files?.translation(found.file) {
            translated = saved
            offer = .ready(needsDownload: false)
            return
        }
        let status = await LanguageAvailability().status(from: reading.source, to: target)
        guard song == found else { return }
        switch status {
        case .installed:
            offer = .ready(needsDownload: false)
            if isOn { ask(for: found, .choice) }
        case .supported where isOn && Self.known.contains(Self.pair(found)):
            offer = .ready(needsDownload: false)
            ask(for: found, .choice)
        // The system would ask for a download: only at the listener's tap.
        case .supported: offer = .ready(needsDownload: true)
        case .unsupported: offer = .none
        @unknown default: offer = .none
        }
    }

    func toggle() {
        guard let song else { return }
        if isShowing {
            isOn = false
        } else {
            isOn = true
            if translated == nil { ask(for: song, .tap) }
        }
    }

    @available(iOS 18.0, macOS 15.0, *)
    func answer(_ request: Request, with session: TranslationSession) async {
        let lines = request.song.reading.lines
        do {
            let found = Dictionary(zip(lines, try await Self.translate(lines, with: session))) { first, _ in first }
            guard song == request.song else { return }
            withAnimation(movesGently ? Self.arrival : nil) { translated = found }
            offer = .ready(needsDownload: false)
            files?.write(translation: found, as: request.song.file)
            Self.known.insert(Self.pair(request.song))
        } catch {
            guard song == request.song, !Task.isCancelled else { return }
            switch request.origin {
            // Without the languages, or stopped by the listener.
            case .tap: isOn = false
            case .choice:
                try? await Task.sleep(for: .seconds(2))
                guard song == request.song, !Task.isCancelled, self.request == request else { return }
                if isOn { return ask(for: request.song, .secondTry) }
            case .secondTry: Self.known.remove(Self.pair(request.song))
            }
        }
        isTranslating = false
        // Answered: opening the lyrics again must not ask the system, or the listener, once more.
        self.request = nil
    }

    @available(iOS 18.0, macOS 15.0, *)
    private nonisolated static func translate(_ lines: [String], with session: TranslationSession) async throws -> [String] {
        try await session.translations(from: lines.map { TranslationSession.Request(sourceText: $0) }).map(\.targetText)
    }

    /// Off the main thread: a long song takes a tenth of a second.
    private nonisolated static func read(_ document: DulcetLyricsDocument, own: [Locale.Language]) async -> DulcetLyricsLanguage.Reading? {
        DulcetLyricsLanguage.reading(of: document.lines.map(\.text), own: own)
    }

    private func ask(for song: Song, _ origin: Origin) {
        requests += 1
        isTranslating = true
        request = Request(id: requests, song: song, origin: origin)
    }

    private static var known: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: knownKey) ?? []) }
        set { UserDefaults.standard.set(newValue.sorted(), forKey: knownKey) }
    }

    private static func pair(_ song: Song) -> String { "\(song.reading.source.minimalIdentifier)>\(song.target.minimalIdentifier)" }

    private func clear() {
        song = nil
        translated = nil
        offer = .none
        isTranslating = false
        request = nil
    }

    /// Names the words and the two languages, so changed lyrics are translated anew, and nothing of either.
    private static func file(_ reading: DulcetLyricsLanguage.Reading, _ target: Locale.Language, _ account: DulcetLibraryReaderAccount) -> String {
        let name = [DulcetPageFiles.owner(account), reading.source.minimalIdentifier, target.minimalIdentifier] + reading.lines
        return SHA256.hash(data: Data(name.joined(separator: "\n").utf8)).map { String(format: "%02x", $0) }.joined()
    }
}

extension View {
    /// Lets the system translate what the page asks for, and ask the listener for languages it has to load.
    @ViewBuilder
    func dulcetLyricsTranslator(_ translation: DulcetLyricsTranslation) -> some View {
        if #available(iOS 18.0, macOS 15.0, *) {
            modifier(DulcetLyricsTranslator(translation: translation))
        } else {
            self
        }
    }
}

@available(iOS 18.0, macOS 15.0, *)
private struct DulcetLyricsTranslator: ViewModifier {
    let translation: DulcetLyricsTranslation
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var configuration: TranslationSession.Configuration?

    func body(content: Content) -> some View {
        content
            .translationTask(configuration) { session in
                guard let request = translation.request else { return }
                await translation.answer(request, with: session)
            }
            .onChange(of: reduceMotion, initial: true) { _, reduces in translation.movesGently = !reduces }
            .onChange(of: translation.request, initial: true) { _, request in
                // Without a request the configuration stays: taking it away would close the system's question about the
                // languages when the song ends.
                guard let song = request?.song else { return }
                // The same two languages as the song before: the same configuration, asked again.
                if configuration?.source == song.reading.source, configuration?.target == song.target {
                    configuration?.invalidate()
                } else {
                    configuration = .init(source: song.reading.source, target: song.target)
                }
            }
    }
}

/// Shows and hides the translation, over the foot of the lyrics.
struct DulcetLyricsTranslationButton: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let translation: DulcetLyricsTranslation
    let color: DulcetRegisteredContrastPair

    var body: some View {
        Button { withAnimation(reduceMotion ? nil : DulcetLyricsTranslation.arrival) { translation.toggle() } } label: {
            Image(systemName: "translate")
                .font(.body.weight(.semibold))
                .symbolEffect(.pulse, isActive: translation.isTranslating)
                .frame(width: DulcetMetrics.minimumTouchTarget, height: DulcetMetrics.minimumTouchTarget)
                .dulcetForeground(color)
                // Selected as the buttons in the player's foot are; the disc is smaller than what a finger may hit.
                .background { Color.primary.opacity(translation.isShowing ? 0.34 : 0.12).clipShape(Circle()).padding(DulcetSpacing.xxs) }
                .background { Color.clear.dulcetFloatingCircle().padding(DulcetSpacing.xxs) }
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        // Its disc has one size, and so has the symbol in it.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .accessibilityLabel(translation.isShowing ? DulcetStrings.lyricsHideTranslation : DulcetStrings.lyricsShowTranslation)
        .accessibilityAddTraits(translation.isShowing ? .isSelected : [])
        .accessibilityIdentifier("dulcet.lyrics.translation")
    }
}

private extension View {
    @ViewBuilder func dulcetFloatingCircle() -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            glassEffect(.regular.interactive(), in: .circle)
        } else {
            background(.ultraThinMaterial, in: Circle())
        }
    }
}

extension DulcetStrings {
    static let lyricsShowTranslation = dynamicText("lyrics.translation.show", fallback: "Show Translation")
    static let lyricsHideTranslation = dynamicText("lyrics.translation.hide", fallback: "Hide Translation")
}
#endif
