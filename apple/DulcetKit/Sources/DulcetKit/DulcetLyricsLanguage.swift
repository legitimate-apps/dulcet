#if os(iOS) || os(macOS)
import Foundation
import NaturalLanguage

/// What a song's lyrics are sung in, as far as a translation needs it (spec §18.4). The server's own word for the
/// language isn't used: most lyrics files don't say, and those that do are often wrong.
enum DulcetLyricsLanguage {
    /// How much of the words must be in another language before a translation is offered: a chorus counts, "oh là là" doesn't.
    static let foreignShare = 0.25
    /// A line this surely in the listener's own language is left out of the translation. OBSERVED over 35 songs in
    /// English and one other language: from here up the lines are the listener's own, and at 0.9 "You'll never
    /// wanna leave" still got "You'll never want to leave" under it.
    static let ownLineCertainty = 0.7
    /// The recognizer reads only the beginning of a text, and a song may open in another language than it goes on in:
    /// it is asked about so many lines at a time.
    static let linesAtOnce = 6
    /// Below this such a group of lines says nothing certain.
    static let groupCertainty = 0.7

    /// "Ooh", "yeah" and the like are in no language, and enough of them read as Dutch. Each letter once: "yeeeah" is "yeah".
    private static let sungSounds: Set<Substring> = ["ah", "eh", "ey", "ha", "hey", "ja", "je", "m", "na", "oh", "uh", "yeah", "yeh"]

    private static func withoutSungSounds(_ line: String) -> String {
        line.split { !$0.isLetter && $0 != "'" && $0 != "\u{2019}" }.filter { word in
            var letters = Substring()
            for letter in word.lowercased() where letter != letters.last { letters.append(letter) }
            return !sungSounds.contains(letters)
        }.joined(separator: " ")
    }

    struct Reading: Equatable, Sendable {
        /// The language to translate from.
        let source: Locale.Language
        /// The lines to translate, each once.
        let lines: [String]
    }

    /// Nil when the lyrics are in a language the listener has, or in none that can be told.
    static func reading(of lines: [String], own: [Locale.Language]) -> Reading? {
        var seen = Set<String>()
        let words = lines.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { $0.contains(where: \.isLetter) && seen.insert($0).inserted }
        let ownCodes = Set(own.compactMap { $0.languageCode?.identifier })
        func isOwn(_ language: NLLanguage) -> Bool {
            Locale.Language(identifier: language.rawValue).languageCode.map { ownCodes.contains($0.identifier) } ?? false
        }

        let recognizer = NLLanguageRecognizer()
        var letters: [NLLanguage: Int] = [:]
        let bare = words.map(withoutSungSounds).filter { !$0.isEmpty }
        for start in stride(from: 0, to: bare.count, by: linesAtOnce) {
            let group = bare[start..<min(start + linesAtOnce, bare.count)].joined(separator: "\n")
            recognizer.reset()
            recognizer.processString(group)
            guard let best = recognizer.languageHypotheses(withMaximum: 1).first, best.value >= groupCertainty,
                  !isOwn(best.key) else { continue }
            letters[best.key, default: 0] += group.count
        }
        let total = bare.reduce(0) { $0 + $1.count }
        guard let main = letters.max(by: { ($0.value, $0.key.rawValue) < ($1.value, $1.key.rawValue) }),
              Double(main.value) >= Double(total) * foreignShare else { return nil }

        // Of a song in two languages, only the lines the listener may not understand.
        recognizer.languageConstraints = [main.key] + own.compactMap { $0.languageCode.map { NLLanguage($0.identifier) } }
        let foreign = words.filter { line in
            recognizer.reset()
            recognizer.processString(line)
            return recognizer.languageHypotheses(withMaximum: 1).first.map { !isOwn($0.key) || $0.value < ownLineCertainty } ?? true
        }
        return foreign.isEmpty ? nil : Reading(source: Locale.Language(identifier: main.key.rawValue), lines: foreign)
    }

    /// Whether the translation says something the line doesn't: names, "la la la" and lines in the listener's own
    /// language come back as they were.
    static func isWorthShowing(_ translation: String, under line: String) -> Bool {
        func bare(_ text: String) -> String {
            text.folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil).filter { $0.isLetter || $0.isNumber }
        }
        let translated = bare(translation)
        return !translated.isEmpty && translated != bare(line)
    }
}
#endif
