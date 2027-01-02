#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// Pure letter-index math shared by Songs, Artists and Albums.
public enum DulcetCatalogIndex {
    public static let letters: [String] = [
        "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
        "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z", "#",
    ]

    /// Stands between two letters where there isn't room for all.
    nonisolated static let gap = "•"

    /// What a strip of `rows` rows shows: letters evenly from A to #, a dot (nil) between each two when there
    /// isn't room for all. The strip stands for every letter all the same.
    nonisolated static func marks(rows: Int) -> [String?] {
        guard rows < letters.count, rows > 2 else { return letters }
        return (0..<rows).map { $0.isMultiple(of: 2) ? letters[$0 * (letters.count - 1) / (rows - 1)] : nil }
    }

    /// Maps a vertical position inside the index strip to its letter, clamped to the strip bounds.
    public nonisolated static func letter(atY y: CGFloat, height: CGFloat, letters: [String] = Self.letters) -> String? {
        guard !letters.isEmpty, height > 0 else { return nil }
        let fraction = min(max(y / height, 0), 0.9999)
        let index = min(max(Int(fraction * CGFloat(letters.count)), 0), letters.count - 1)
        return letters[index]
    }

    /// Whether an A-Z scrubber applies to `query` under the current sorts. For Songs and Albums they are
    /// the order the rows are in, which is not always the one chosen.
    public nonisolated static func isAvailable(
        for query: DulcetLibraryQuery,
        songsSort: String = "title",
        artistsSort: String = "title",
        albumsSort: String = "title"
    ) -> Bool {
        switch query {
        case .songs:
            return ["title", "artist"].contains(songsSort.lowercased())
        case .artists:
            return artistsSort.lowercased() == "title"
        case .allAlbums:
            return ["title", "artist"].contains(albumsSort)
        case let .albums(type):
            return type == .alphabeticalByName || type == .alphabeticalByArtist
        default:
            return false
        }
    }
}

extension DulcetCatalogIndex {
    /// The words an artist's name is filed without. Core sorts by the same ones.
    private nonisolated static let articles = ["The ", "El ", "La ", "Los ", "Las ", "Le ", "Les "]

    private nonisolated static func isLeadingMark(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.properties.generalCategory {
        case .connectorPunctuation, .dashPunctuation, .openPunctuation, .closePunctuation,
             .initialPunctuation, .finalPunctuation, .otherPunctuation,
             .format, .control, .spaceSeparator, .lineSeparator, .paragraphSeparator:
            return true
        default:
            return false
        }
    }

    private nonisolated static func isLetterOrDigit(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter,
             .decimalNumber:
            return true
        default:
            return false
        }
    }

    /// Leaves out leading punctuation, format, control and space characters when a letter or digit follows.
    nonisolated static func stripLeadingMarks(_ value: Substring) -> Substring {
        let scalars = value.unicodeScalars
        var index = scalars.startIndex
        while index < scalars.endIndex, isLeadingMark(scalars[index]) {
            index = scalars.index(after: index)
        }
        guard index > scalars.startIndex, index < scalars.endIndex, isLetterOrDigit(scalars[index]) else {
            return value
        }
        return Substring(scalars[index...])
    }

    private nonisolated static func trimForIndex(_ name: String, skipsArticle: Bool) -> Substring {
        var name = Substring(name).drop { $0.isWhitespace }
        if skipsArticle, let article = articles.first(where: { name.count > $0.count && name.prefix($0.count).lowercased() == $0.lowercased() }) {
            name = name.dropFirst(article.count).drop { $0.isWhitespace }
        }
        return name
    }

    private nonisolated static func asciiLetter(of value: Substring) -> String {
        guard let first = value.first else { return "#" }
        let folded = String(first).folding(options: [.diacriticInsensitive, .widthInsensitive, .caseInsensitive], locale: nil).uppercased()
        guard let letter = folded.first, letter.isASCII, letter.isLetter else { return "#" }
        return String(letter)
    }

    /// The letter a name is filed under; "#" for one that starts with none from A to Z.
    nonisolated static func letter(of name: String, skipsArticle: Bool) -> String {
        asciiLetter(of: stripLeadingMarks(trimForIndex(name, skipsArticle: skipsArticle)))
    }

    /// The heading letter of each row in the order it stands in. A row behind a mark keeps its letter where that fits
    /// between its neighbours; a server that sorts the marks elsewhere has it under "#".
    nonisolated static func rowLetters(of entries: [(name: String, skipsArticle: Bool)]) -> [String] {
        var letters: [String] = []
        var marked: [Bool] = []
        for entry in entries {
            let name = trimForIndex(entry.name, skipsArticle: entry.skipsArticle)
            let bare = stripLeadingMarks(name)
            letters.append(asciiLetter(of: bare))
            marked.append(letters.last != "#" && bare.startIndex != name.startIndex)
        }
        guard marked.contains(true) else { return letters }
        let plain = letters.indices.filter { !marked[$0] && letters[$0] != "#" }
        let falls = plain.first.map { letters[$0] } ?? "" > plain.last.map { letters[$0] } ?? ""
        var following: [String?] = Array(repeating: nil, count: letters.count)
        for index in letters.indices.dropLast().reversed() {
            following[index] = marked[index + 1] ? following[index + 1] : letters[index + 1]
        }
        var previous: String?
        for index in letters.indices {
            let letter = letters[index]
            if marked[index], letter != previous {
                let before = previous == "#" ? nil : previous
                let after = following[index] == "#" ? nil : following[index]
                let (low, high) = falls ? (after, before) : (before, after)
                if before == nil && after == nil || letter < low ?? letter || letter > high ?? letter { letters[index] = "#" }
            }
            previous = letters[index]
        }
        return letters
    }

    /// Whether `letter` begins after `previous`. One out of order is a list sorted by something else, such
    /// as a sort name, where a heading would be wrong.
    nonisolated static func begins(_ letter: String, after previous: String?) -> Bool {
        guard let previous, previous != letter else { return previous == nil }
        return letter == "#" || previous == "#" || letter > previous
    }
}

/// A row of an alphabetical list, or the letter over the rows that start with it. A flat list of them
/// lets a `List` count its rows without building them.
enum DulcetLetteredRow: Identifiable {
    struct HeadingID: Hashable { let item: DulcetProviderItemID }

    case heading(String, over: DulcetProviderItemID)
    case item(Int, DulcetReaderItem, underHeading: Bool)

    var id: AnyHashable {
        switch self {
        case let .heading(_, item): HeadingID(item: item)
        case let .item(_, item, _): item.id
        }
    }

    nonisolated static func rows(_ items: [DulcetReaderItem], lettered: Bool, byArtist: Bool = false) -> [DulcetLetteredRow] {
        var rows: [DulcetLetteredRow] = []
        rows.reserveCapacity(items.count + DulcetCatalogIndex.letters.count)
        let letters = lettered ? DulcetCatalogIndex.rowLetters(of: items.map {
            (byArtist ? $0.artistName ?? "" : $0.title ?? "", byArtist || $0.kind != .track)
        }) : []
        var previous: String?
        for (index, item) in items.enumerated() {
            var underHeading = false
            if lettered {
                let letter = letters[index]
                underHeading = DulcetCatalogIndex.begins(letter, after: previous)
                if underHeading { rows.append(.heading(letter, over: item.id)) }
                previous = letter
            }
            rows.append(.item(index, item, underHeading: underHeading))
        }
        return rows
    }
}

#if os(iOS)
struct DulcetLetterHeading: View {
    let letter: String

    var body: some View {
        Text(letter)
            .font(.headline)
            .dulcetForeground(.primaryTextOnWindow)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, DulcetSpacing.md)
            .padding(.bottom, DulcetSpacing.xs)
            .accessibilityAddTraits(.isHeader)
    }
}
#endif

enum DulcetCatalogIndexMetrics {
    static let barWidth: CGFloat = 22
    static let trailingContentReserve: CGFloat = 20
    static let trailingEdgePadding: CGFloat = 2
    static let verticalMargin: CGFloat = 12
    static let letterFontSize: CGFloat = 11
    static let letterRowHeight: CGFloat = 15
    static let badgeSize: CGFloat = 48
    static let badgeCornerRadius: CGFloat = 12
    static let badgeGap: CGFloat = 10
    static let remoteDebounceMilliseconds: Int = 120
    static let badgeDismissMilliseconds: Int = 350
}

#if !os(tvOS)
/// A-Z vertical scrubber overlaid on the trailing edge of alphabetical catalog lists.
struct DulcetCatalogIndexBar: View {
    let model: DulcetLibraryWindowModel
    @State private var barHeight: CGFloat = 0
    @State private var activeLetter: String?
    @State private var lastDispatchedLetter: String?
    @State private var pendingJumpTask: Task<Void, Never>?
    @State private var badgeDismissTask: Task<Void, Never>?
#if os(iOS)
    @State private var selectionFeedback = UISelectionFeedbackGenerator()
#endif

    private var prefersImmediateJump: Bool {
        guard let window = model.window else { return true }
        return !window.growsAtEnd && window.leadingOffset == 0
    }

    var body: some View {
        if model.window?.hasContent == true {
            HStack(spacing: DulcetCatalogIndexMetrics.badgeGap) {
                if let activeLetter {
                    Text(activeLetter)
                        .font(.title2.weight(.semibold))
                        .dulcetForeground(.primaryTextOnRegularMaterial)
                        .frame(width: DulcetCatalogIndexMetrics.badgeSize, height: DulcetCatalogIndexMetrics.badgeSize)
                        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: DulcetCatalogIndexMetrics.badgeCornerRadius, style: .continuous))
                        .accessibilityHidden(true)
                }
                // An iPhone held sideways is too low for all of them.
                ViewThatFits(in: .vertical) {
                    strip(rows: 27)
                    strip(rows: 19)
                    strip(rows: 13)
                    strip(rows: 9)
                }
                .onGeometryChange(for: CGFloat.self) { proxy in
                    proxy.size.height
                } action: { newHeight in
                    if newHeight.isFinite, newHeight > 0 {
                        barHeight = newHeight
                    }
                }
                .contentShape(Rectangle())
                .highPriorityGesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            guard let letter = DulcetCatalogIndex.letter(atY: value.location.y, height: barHeight) else { return }
                            handleScrub(to: letter)
                        }
                        .onEnded { value in
                            let finalLetter = DulcetCatalogIndex.letter(atY: value.location.y, height: barHeight) ?? activeLetter
                            if let finalLetter {
                                finishScrub(at: finalLetter)
                            }
                        }
                )
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.catalog.index")
            }
            .padding(.trailing, DulcetCatalogIndexMetrics.trailingEdgePadding)
            .padding(.vertical, DulcetCatalogIndexMetrics.verticalMargin)
            .onDisappear {
                pendingJumpTask?.cancel()
                badgeDismissTask?.cancel()
            }
        }
    }

    private func strip(rows: Int) -> some View {
        VStack(spacing: 0) {
            ForEach(Array(DulcetCatalogIndex.marks(rows: rows).enumerated()), id: \.offset) { _, letter in
                Text(letter ?? DulcetCatalogIndex.gap)
                    .font(.system(size: DulcetCatalogIndexMetrics.letterFontSize, weight: .semibold))
                    .dulcetForeground(.accentTextOnWindow)
                    .frame(width: DulcetCatalogIndexMetrics.barWidth, height: DulcetCatalogIndexMetrics.letterRowHeight)
                    .contentShape(Rectangle())
                    .accessibilityHidden(letter == nil)
                    .accessibilityAddTraits(.isButton)
                    .accessibilityLabel(letter ?? DulcetCatalogIndex.gap)
                    .accessibilityIdentifier("dulcet.catalog.index.\(letter ?? "dot")")
                    .accessibilityAction { if let letter { dispatchImmediate(letter) } }
            }
        }
    }

    private func handleScrub(to letter: String) {
        badgeDismissTask?.cancel()
        guard activeLetter != letter else { return }
        activeLetter = letter
#if os(iOS)
        selectionFeedback.selectionChanged()
#endif
        if prefersImmediateJump {
            pendingJumpTask?.cancel()
            lastDispatchedLetter = letter
            model.jumpToLetter(letter)
        } else {
            pendingJumpTask?.cancel()
            pendingJumpTask = Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(DulcetCatalogIndexMetrics.remoteDebounceMilliseconds))
                guard !Task.isCancelled else { return }
                lastDispatchedLetter = letter
                model.jumpToLetter(letter)
            }
        }
    }

    private func finishScrub(at letter: String) {
        pendingJumpTask?.cancel()
        if lastDispatchedLetter != letter {
            model.jumpToLetter(letter)
        }
        lastDispatchedLetter = nil
        scheduleBadgeDismiss()
    }

    private func dispatchImmediate(_ letter: String) {
        pendingJumpTask?.cancel()
        badgeDismissTask?.cancel()
        activeLetter = letter
        lastDispatchedLetter = nil
        model.jumpToLetter(letter)
        scheduleBadgeDismiss()
    }

    private func scheduleBadgeDismiss() {
        badgeDismissTask?.cancel()
        badgeDismissTask = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(DulcetCatalogIndexMetrics.badgeDismissMilliseconds))
            guard !Task.isCancelled else { return }
            activeLetter = nil
        }
    }
}
#endif
#endif
