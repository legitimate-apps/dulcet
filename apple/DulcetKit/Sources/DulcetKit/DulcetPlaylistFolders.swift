import Foundation
import Observation

// The folders a person sorts the playlists of their library into (spec §29.9). They are that person's alone.

public struct DulcetPlaylistFolder: Identifiable, Sendable, Hashable {
    public let id: String
    public let name: String
    /// The folder it is in; nil at the top.
    public let parent: String?

    public init(id: String, name: String, parent: String?) {
        self.id = id
        self.name = name
        self.parent = parent
    }
}

/// A person's folders, and which playlist is in which. A list of playlists comes with them (`DulcetLibraryWindow`).
public struct DulcetPlaylistFolderTree: Sendable, Hashable {
    /// By name.
    public let folders: [DulcetPlaylistFolder]
    /// The folder of each playlist that is in one, by the playlist's raw id.
    public let places: [String: String]

    public init(folders: [DulcetPlaylistFolder], places: [String: String]) {
        self.folders = folders.sorted {
            switch $0.name.localizedStandardCompare($1.name) {
            case .orderedAscending: true
            case .orderedDescending: false
            case .orderedSame: $0.id < $1.id
            }
        }
        self.places = places
    }

    func folder(_ id: String?) -> DulcetPlaylistFolder? { id.flatMap { id in folders.first { $0.id == id } } }

    func folders(in parent: String?) -> [DulcetPlaylistFolder] { folders.filter { $0.parent == parent } }

    /// It and what it is in, from the top.
    func path(to id: String?) -> [DulcetPlaylistFolder] {
        var path: [DulcetPlaylistFolder] = []
        var next = folder(id)
        while let folder = next, path.count < folders.count {
            path.insert(folder, at: 0)
            next = self.folder(folder.parent)
        }
        return path
    }

    /// Whether a folder is `other` or somewhere in it.
    func isFolder(_ id: String?, within other: String) -> Bool { path(to: id).contains { $0.id == other } }

    /// Every folder after the one it is in.
    var fromTheTop: [DulcetPlaylistFolder] {
        func with(_ folder: DulcetPlaylistFolder) -> [DulcetPlaylistFolder] { [folder] + folders(in: folder.id).flatMap(with) }
        return folders(in: nil).flatMap(with)
    }

    /// Where a playlist or a folder is; nil at the top.
    func place(of item: DulcetReaderItem) -> String? { item.kind == .playlistFolder ? folder(item.id.rawID)?.parent : places[item.id.rawID] }

    /// Whether `item` can be put into `folder`, or to the top, and isn't there already.
    func takes(_ item: DulcetReaderItem, into folder: String?) -> Bool {
        guard place(of: item) != folder else { return false }
        return item.kind != .playlistFolder || !isFolder(folder, within: item.id.rawID)
    }

    /// What one page of playlists lists of `playlists`: the folders in `folder`, then the playlists there in their own order.
    func items(in folder: String?, of playlists: [DulcetReaderItem], on server: String) -> [DulcetReaderItem] {
        let inners = folders(in: folder)
        var held: [String: [DulcetReaderItem]] = [:]
        for playlist in playlists where !inners.isEmpty {
            guard let place = places[playlist.id.rawID], let inner = path(to: place).first(where: { $0.parent == folder }) else { continue }
            held[inner.id, default: []].append(playlist)
        }
        return inners.compactMap { DulcetReaderItem(folder: $0, holding: held[$0.id] ?? [], on: server) }
            + playlists.filter { places[$0.id.rawID] == folder }
    }
}

extension DulcetReaderItem {
    /// A folder in a list of playlists. `playlists` are those in it and in its own folders.
    init?(folder: DulcetPlaylistFolder, holding playlists: [DulcetReaderItem], on server: String) {
        self.init(kind: DulcetReaderItemKind.playlistFolder.rawValue, providerInstanceID: server, rawID: folder.id, title: folder.name,
                  artistName: nil, artistRawID: nil, albumTitle: nil, albumRawID: nil, year: nil, genre: nil, durationMilliseconds: nil,
                  songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil, artworkKey: nil, owner: nil,
                  favourite: nil, rating: nil, playCount: nil, playability: nil, detailComplete: true, metadataMissing: false,
                  // One shared with the person must be seen from the page they open first.
                  standing: .init(isNew: playlists.contains(where: \.standing.isNew)),
                  covers: playlists.prefix(4).map { $0.covers.first ?? $0.artwork }, playlistCount: playlists.isEmpty ? nil : playlists.count)
    }
}

extension DulcetLibraryWindow {
    /// What a page of playlists on `server` lists: all of them, or, where the server keeps folders, what is in `folder`.
    public func playlists(in folder: String?, on server: String?) -> [DulcetReaderItem] {
        guard let playlistFolders, let server else { return items }
        return playlistFolders.items(in: folder, of: items, on: server)
    }
}

/// What a reader offers for folders; the app target adapts the core's client to it. All of it shows on the open lists
/// at once and reaches the server when there is a connection.
@MainActor
public protocol DulcetPlaylistFolderKeeping: AnyObject {
    func createPlaylistFolder(named name: String, in parent: String?, holding playlistIDs: [String])
    func renamePlaylistFolder(_ id: String, to name: String)
    func movePlaylistFolder(_ id: String, into parent: String?)
    /// What is in it moves up to where it is.
    func deletePlaylistFolder(_ id: String)
    func putPlaylists(_ playlistIDs: [String], into folder: String?)
    /// `told` gets the name of a folder the server left where it was, and of the one it should have gone into.
    func observeRefusedPlaylistFolders(_ told: @escaping @MainActor (String, String?) -> Void)
}

@MainActor
@Observable
public final class DulcetPlaylistFolders {
    @ObservationIgnored private let keeping: any DulcetPlaylistFolderKeeping
    /// As the last list of the person's playlists had them; nil where the server keeps none.
    private(set) var tree: DulcetPlaylistFolderTree?

    init(keeping: any DulcetPlaylistFolderKeeping, post: @escaping @MainActor (String) -> Void) {
        self.keeping = keeping
        keeping.observeRefusedPlaylistFolders { name, into in post(DulcetStrings.folderRefused(name, into)) }
    }

    func listed(_ tree: DulcetPlaylistFolderTree?) {
        if self.tree != tree { self.tree = tree }
    }

    func create(_ name: String, in parent: String?, holding playlists: [String] = []) {
        keeping.createPlaylistFolder(named: name, in: parent, holding: playlists)
    }

    func rename(_ id: String, to name: String) { keeping.renamePlaylistFolder(id, to: name) }

    func delete(_ id: String) { keeping.deletePlaylistFolder(id) }

    /// Puts a playlist or a folder into `folder`, or to the top.
    func put(_ item: DulcetReaderItem, into folder: String?) {
        guard tree?.takes(item, into: folder) == true else { return }
        if item.kind == .playlistFolder { keeping.movePlaylistFolder(item.id.rawID, into: folder) }
        else { keeping.putPlaylists([item.id.rawID], into: folder) }
    }

    /// A playlist made a moment ago is in no list yet.
    func put(newPlaylist id: String, into folder: String) { keeping.putPlaylists([id], into: folder) }
}

extension DulcetStrings {
    static let folderNew = dynamicText("playlist.folder.new", fallback: "New Folder")
    static let folderNewEllipsis = dynamicText("playlist.folder.new.ellipsis", fallback: "New Folder\u{2026}")
    static let folderNewPlaylistFolder = dynamicText("playlist.folder.new.menu", fallback: "New Playlist Folder\u{2026}")
    static let folderName = dynamicText("playlist.folder.name", fallback: "Folder Name")
    static let folderMove = dynamicText("playlist.folder.move", fallback: "Move to Folder")
    static let folderDelete = dynamicText("playlist.folder.delete", fallback: "Delete Folder")
    static let folderDeleteKeeps = dynamicText("playlist.folder.delete.keeps", fallback: "The playlists in it stay in your library.")
    static let folderEmpty = dynamicText("playlist.folder.empty", fallback: "No Playlists in This Folder")
    static func folderRemove(_ name: String) -> String { dynamicFormatted("playlist.folder.remove", fallback: "Remove from \u{201C}%@\u{201D}", name) }
    static func folderDeleteQuestion(_ name: String) -> String { dynamicFormatted("playlist.folder.delete.question", fallback: "Delete \u{201C}%@\u{201D}?", name) }
    static func folderRefused(_ name: String, _ into: String?) -> String {
        into.map { dynamicFormatted("playlist.folder.refused.into", fallback: "\u{201C}%1$@\u{201D} can\u{2019}t go into \u{201C}%2$@\u{201D}", name, $0) }
            ?? dynamicFormatted("playlist.folder.refused", fallback: "\u{201C}%@\u{201D} wasn\u{2019}t saved", name)
    }
}
