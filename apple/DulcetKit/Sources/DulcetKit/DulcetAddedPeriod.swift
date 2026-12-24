import Foundation

/// How long ago an album was added, in the steps Music's Recently Added goes back by.
enum DulcetAddedPeriod: Hashable {
    case thisWeek, thisMonth, lastThreeMonths, lastSixMonths, thisYear
    case year(Int)

    init(_ added: Date, now: Date, calendar: Calendar) {
        func isSame(_ step: Calendar.Component) -> Bool { calendar.isDate(added, equalTo: now, toGranularity: step) }
        func isWithin(months: Int) -> Bool { calendar.date(byAdding: .month, value: -months, to: now).map { added >= $0 } ?? false }
        if added >= now || isSame(.weekOfYear) {
            self = .thisWeek
        } else if isSame(.month) {
            self = .thisMonth
        } else if isWithin(months: 3) {
            self = .lastThreeMonths
        } else if isWithin(months: 6) {
            self = .lastSixMonths
        } else if isSame(.year) {
            self = .thisYear
        } else {
            self = .year(calendar.component(.year, from: added))
        }
    }

    var title: String {
        switch self {
        case .thisWeek: DulcetStrings.addedThisWeek
        case .thisMonth: DulcetStrings.addedThisMonth
        case .lastThreeMonths: DulcetStrings.addedLastThreeMonths
        case .lastSixMonths: DulcetStrings.addedLastSixMonths
        case .thisYear: DulcetStrings.addedThisYear
        case let .year(year): year.formatted(.number.grouping(.never))
        }
    }

    struct Group: Identifiable {
        /// Nil for albums whose time the server did not say: last, and without a heading.
        let id: DulcetAddedPeriod?
        var albums: [DulcetReaderItem]
        var title: String? { id?.title }
    }

    /// `albums` in the order they come, newest first, under when each was `added`, by its raw id.
    static func groups(_ albums: [DulcetReaderItem], added: [String: Date], now: Date = .now,
                       calendar: Calendar = .current) -> [Group] {
        var groups: [Group] = []
        var undated = Group(id: nil, albums: [])
        for album in albums {
            guard let time = added[album.id.rawID] else { undated.albums.append(album); continue }
            let period = Self(time, now: now, calendar: calendar)
            if let index = groups.firstIndex(where: { $0.id == period }) {
                groups[index].albums.append(album)
            } else {
                groups.append(Group(id: period, albums: [album]))
            }
        }
        return undated.albums.isEmpty ? groups : groups + [undated]
    }
}
