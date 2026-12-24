#if os(iOS) || os(macOS)
import SwiftUI

/// What the typed words could become, from what they found: "rad" offers "radiohead". Read from the results on
/// the page, so it asks nobody and offers nothing that finds nothing.
struct DulcetSearchWords: Hashable, Identifiable {
    let text: String
    /// The part of `text` that is typed already; nil where the typed words were a slip.
    let typed: Range<String.Index>?
    var id: String { text }

    static let shown = 3

    static func offered(for query: String, in results: [DulcetSearchResult]) -> [DulcetSearchWords] {
        let query = query.split(whereSeparator: \.isWhitespace).joined(separator: " ").lowercased()
        guard !query.isEmpty, let first = results.first else { return [] }
        var words: [DulcetSearchWords] = []
        var seen: Set<String> = []
        func offer(_ name: String, evenWithout: Bool = false) {
            let text = plain(name), typed = place(of: query, in: text)
            guard words.count < shown, !text.isEmpty, typed != nil || evenWithout, seen.insert(folded(text)).inserted else { return }
            words.append(DulcetSearchWords(text: text, typed: typed))
        }
        let names = results.prefix(considered).flatMap { result in [result.title] + result.credits.map(\.name) }
        // A name typed to its end comes first, then what begins with the typed words, then what has them further on.
        for name in names where folded(plain(name)) == folded(query) { offer(name) }
        for name in names where folded(plain(name)).hasPrefix(folded(query)) { offer(name) }
        // An artist's name leads on to their music.
        for result in results.prefix(considered) where result.kind != .artist {
            for name in result.credits.map({ plain($0.name) + " " + plain(result.title) }) where folded(name).hasPrefix(folded(query)) { offer(name) }
        }
        for name in names { offer(name) }
        // Nothing found has the words in it: they were a slip of the finger, unless a line of the lyrics has them.
        if words.isEmpty, first.lyricLine == nil, !has(first, allOf: query) { offer(first.title, evenWithout: true) }
        return words
    }

    private static let considered = 40

    /// A name as somebody would type it: small, and without "(Remastered 2009)".
    private static func plain(_ name: String) -> String {
        let end = name.dropFirst().firstIndex { $0 == "(" || $0 == "[" } ?? name.endIndex
        return name[..<end].trimmingCharacters(in: .whitespaces).lowercased()
    }

    private static let loosely: String.CompareOptions = [.caseInsensitive, .diacriticInsensitive, .widthInsensitive]

    private static func folded(_ text: String) -> String { text.folding(options: loosely, locale: nil) }

    /// Where `query` stands in `text`, from the beginning of a word.
    private static func place(of query: String, in text: String) -> Range<String.Index>? {
        var from = text.startIndex
        while let found = text.range(of: query, options: loosely, range: from..<text.endIndex) {
            if found.lowerBound == text.startIndex || !text[text.index(before: found.lowerBound)].isLetter { return found }
            from = text.index(after: found.lowerBound)
        }
        return nil
    }

    private static func has(_ result: DulcetSearchResult, allOf query: String) -> Bool {
        let text = folded(([result.title, result.albumTitle ?? ""] + result.credits.map(\.name)).joined(separator: " "))
        return folded(query).split(separator: " ").allSatisfy { text.contains($0) }
    }

    /// The typed part stands out from what would be added.
    func line(typed loud: DulcetRegisteredContrastPair, added quiet: DulcetRegisteredContrastPair) -> AttributedString {
        var line = AttributedString(text)
        line.foregroundColor = quiet.foreground
        if let typed, let part = Range(typed, in: line) { line[part].foregroundColor = loud.foreground }
        return line
    }
}

#if os(iOS)
/// The offered words over the results, while the person is typing.
struct DulcetSearchWordRows: View {
    let words: [DulcetSearchWords]
    let choose: (String) -> Void

    var body: some View {
        ForEach(Array(words.enumerated()), id: \.element) { place, word in
            Button { choose(word.text) } label: {
                HStack(spacing: DulcetSpacing.sm) {
                    Image(systemName: "magnifyingglass").dulcetForeground(.primaryTextOnWindow).accessibilityHidden(true)
                    Text(word.line(typed: .primaryTextOnWindow, added: .secondaryTextOnWindow)).lineLimit(1)
                }
                .frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget, alignment: .leading)
                .contentShape(.rect)
            }
            .dulcetRowButtonStyle()
            // In a stack of its own: beside the row's content a divider stands upright.
            .overlay(alignment: .bottom) { VStack(spacing: 0) { Divider() } }
            .accessibilityLabel(word.text)
            .accessibilityIdentifier("dulcet.search.word.\(place)")
        }
    }
}
#endif
#endif
