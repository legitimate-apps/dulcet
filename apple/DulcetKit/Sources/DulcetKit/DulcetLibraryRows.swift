#if os(iOS)
import Foundation

/// Which pages the Library tab lists under each library, and in what order. Kept on this device.
struct DulcetLibraryRows: Equatable {
    enum Row: String {
        case playlists, artists, albums, songs, genres, downloaded, favorites, requests
    }

    struct Entry: Equatable {
        let row: Row
        var isShown = true
    }

    private var entries: [DulcetLibraryPlace: [Entry]] = [:]

    subscript(place: DulcetLibraryPlace) -> [Entry] { entries[place] ?? [] }

    init(from defaults: UserDefaults = .standard) {
        for place in DulcetLibraryPlace.allCases {
            let all = Self.all(in: place)
            // A row that is not shown has a minus before its name.
            let saved = (defaults.stringArray(forKey: Self.key(place)) ?? []).compactMap { word in
                Row(rawValue: word.hasPrefix("-") ? String(word.dropFirst()) : word)
                    .map { Entry(row: $0, isShown: !word.hasPrefix("-")) }
            }.filter { all.contains($0.row) }
            // A page newer than the saved order stands after it.
            entries[place] = saved + all.filter { row in !saved.contains { $0.row == row } }.map { Entry(row: $0) }
        }
    }

    func save(to defaults: UserDefaults = .standard) {
        for (place, list) in entries {
            defaults.set(list.map { ($0.isShown ? "" : "-") + $0.row.rawValue }, forKey: Self.key(place))
        }
    }

    mutating func show(_ shown: Set<Row>, of offered: [Row], in place: DulcetLibraryPlace) {
        entries[place] = self[place].map { offered.contains($0.row) ? Entry(row: $0.row, isShown: shown.contains($0.row)) : $0 }
    }

    /// Puts the offered rows in this order. The others keep their places.
    mutating func order(_ offered: [Row], in place: DulcetLibraryPlace) {
        let shown = Dictionary(uniqueKeysWithValues: self[place].map { ($0.row, $0.isShown) })
        var next = offered.makeIterator()
        entries[place] = self[place].map { entry in
            guard offered.contains(entry.row), let row = next.next() else { return entry }
            return Entry(row: row, isShown: shown[row] ?? true)
        }
    }

    private static func all(in place: DulcetLibraryPlace) -> [Row] {
        switch place {
        case .myLibrary: [.playlists, .artists, .albums, .songs, .downloaded, .favorites, .requests]
        case .server: [.artists, .albums, .songs, .genres]
        }
    }

    private static func key(_ place: DulcetLibraryPlace) -> String { "dulcet.library.rows.\(place.rawValue)" }
}
#endif
