import Foundation

enum DulcetReleaseDatePresentation {
    private static let validYears = 1000...9999

    static func year(_ year: Int?, originalReleaseDate: String? = nil) -> Int? {
        let originalYear = originalReleaseDate.flatMap { Int($0.split(separator: "-").first ?? "") }
        return [year, originalYear].compactMap { $0 }.first(where: validYears.contains)
    }

    static func originalDate(_ date: String?) -> String? {
        guard let date, let year = Int(date.split(separator: "-").first ?? ""), validYears.contains(year) else { return nil }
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
