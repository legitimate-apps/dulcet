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
}
