import Foundation

enum DulcetReleaseDatePresentation {
    /// A server's year 1, or any other before records were sold, is a tag left unset rather than a date.
    private static let validYears = 1900...9999

    private static func yearComponent(_ date: String) -> Int? {
        date.split(separator: "-", omittingEmptySubsequences: false).first.flatMap { Int($0) }
    }

    static func year(_ year: Int?, originalReleaseDate: String? = nil) -> Int? {
        let originalYear = originalReleaseDate.flatMap { yearComponent($0) }
        return [year, originalYear].compactMap { $0 }.first(where: validYears.contains)
    }

    static func originalDate(_ date: String?) -> String? {
        guard let date, let year = yearComponent(date), validYears.contains(year) else { return nil }
        return date
    }

    /// The date as a person reads it, in their own format: "Feb 1, 2026", or "Feb 2026" or "2026" when the
    /// server knows no more. Its spaces do not break, so a narrow line never splits it.
    static func text(_ date: String?, locale: Locale = .autoupdatingCurrent) -> String? {
        guard let date = originalDate(date), let year = yearComponent(date) else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        let parts = date.prefix { $0 != "T" }.split(separator: "-").map { Int($0) ?? 0 }
        let month = parts.count > 1 && (1...12).contains(parts[1]) ? parts[1] : nil
        guard let month, let first = calendar.date(from: DateComponents(year: year, month: month, day: 1)) else {
            return String(year)
        }
        var style = Date.FormatStyle(locale: locale, calendar: calendar, timeZone: calendar.timeZone).year().month(.abbreviated)
        var shown = first
        if parts.count > 2, let days = calendar.range(of: .day, in: .month, for: first), days.contains(parts[2]),
           let day = calendar.date(byAdding: .day, value: parts[2] - 1, to: first) {
            style = style.day()
            shown = day
        }
        return shown.formatted(style).replacingOccurrences(of: " ", with: "\u{00A0}")
    }

    /// The date for sorting and comparing; ``text(_:locale:)`` is the one to show.
    static func date(year: Int?, originalReleaseDate: String?) -> String? {
        if let date = originalDate(originalReleaseDate) { return date }
        return Self.year(year).map(String.init)
    }
}

extension DulcetReaderItem {
    var displayReleaseYear: Int? {
        DulcetReleaseDatePresentation.year(year, originalReleaseDate: originalReleaseDate)
    }

    var displayReleaseDate: String? {
        DulcetReleaseDatePresentation.date(year: year, originalReleaseDate: originalReleaseDate)
    }

    var displayReleaseText: String? { DulcetReleaseDatePresentation.text(displayReleaseDate) }
}
