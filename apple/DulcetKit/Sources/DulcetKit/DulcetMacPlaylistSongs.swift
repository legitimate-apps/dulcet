#if os(macOS)
import SwiftUI

/// A song row in a Mac list that chooses its rows itself: what the row stands on, the list's columns and
/// the menu.
struct DulcetMacListRow {
    let surface: DulcetTrackRowSurface
    let columns: DulcetMacListColumns
    let menu: AnyView
}

/// Song, Artist, Album and Time, as a playlist has them in Music. A narrow page keeps the artist and the
/// album under the title.
struct DulcetMacListColumns: Equatable {
    let artist: CGFloat?
    let album: CGFloat?

    init(width: CGFloat) {
        let hasRoom = width >= DulcetMetrics.macListColumnsMinWidth
        artist = hasRoom ? (width * DulcetMetrics.macListArtistShare).rounded() : nil
        album = hasRoom ? (width * DulcetMetrics.macListAlbumShare).rounded() : nil
    }
}

/// A song at its place in a playlist. A playlist can hold one song twice, so the copy, counted from the top,
/// is part of who it is.
struct DulcetMacPlaylistRow: Identifiable {
    struct ID: Hashable {
        let song: DulcetProviderItemID
        let copy: Int
        var entryKey: String? = nil
    }

    let id: ID
    let index: Int
    let item: DulcetReaderItem

    static func rows(of items: [DulcetReaderItem]) -> [DulcetMacPlaylistRow] {
        var copies: [DulcetProviderItemID: Int] = [:]
        return items.enumerated().map { index, item in
            let copy = copies[item.id, default: 0]
            copies[item.id] = copy + 1
            return DulcetMacPlaylistRow(id: ID(song: item.id, copy: item.playlistEntryKey == nil ? copy : 0,
                                                entryKey: item.playlistEntryKey), index: index, item: item)
        }
    }

    static func matching(_ id: ID, in rows: [DulcetMacPlaylistRow]) -> DulcetMacPlaylistRow? {
        rows.first { $0.id == id } ?? rows.first { $0.id.song == id.song }
    }

    /// The songs still chosen once the list went from `old` to `new`. With one copy more or fewer a count
    /// names another copy, and Delete must never take one that nobody chose.
    static func chosen(_ chosen: Set<ID>, from old: [ID], to new: [ID]) -> Set<ID> {
        let before = Dictionary(grouping: old, by: \.song).mapValues(\.count)
        let after = Dictionary(grouping: new, by: \.song).mapValues(\.count)
        return chosen.filter { before[$0.song] == after[$0.song] }
    }

    /// The same songs chosen at their new places: one moved past another copy of itself changes its count.
    static func chosen(_ chosen: Set<ID>, moving source: IndexSet, to destination: Int, in items: [DulcetReaderItem])
        -> (items: [DulcetReaderItem], chosen: Set<ID>) {
        var order = rows(of: items)
        order.move(fromOffsets: source, toOffset: destination)
        let moved = order.map(\.item)
        return (moved, Set(zip(order, rows(of: moved)).filter { chosen.contains($0.0.id) }.map(\.1.id)))
    }

    static func listed(arranged: [DulcetReaderItem]? = nil, songs: [DulcetReaderItem]? = nil, in window: DulcetLibraryWindow) -> [DulcetReaderItem] {
        arranged ?? songs ?? window.items
    }

    static func playback(
        startingAt row: DulcetMacPlaylistRow,
        arranged: [DulcetReaderItem]? = nil,
        songs: [DulcetReaderItem]? = nil,
        in window: DulcetLibraryWindow
    ) -> (tracks: [DulcetTrack], startIndex: Int?) {
        listed(arranged: arranged, songs: songs, in: window).playableStarting(at: row.index)
    }
}

/// A playlist on the Mac: its header, then its songs in columns, as in Music. A click chooses a song, Shift
/// and Command choose several, Return and a double click play. In a playlist of one's own dragging moves
/// the songs chosen and Delete takes them out.
struct DulcetMacPlaylistSongs<Header: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.controlActiveState) private var controlActiveState
    @Environment(\.undoManager) private var undoManager
    let model: DulcetLibraryWindowModel
    let window: DulcetLibraryWindow
    /// Nil for Favorites, which nobody arranges.
    let playlistID: DulcetProviderItemID?
    /// What a list without a header of its own is called.
    var name: String? = nil
    /// The window's songs, where it holds more than songs.
    var songs: [DulcetReaderItem]? = nil
    var find = DulcetStrings.findInPlaylist
    let sourceKind: DulcetPlaybackQueueSourceKind
    let sourceID: DulcetProviderItemID?
    @ViewBuilder let header: (CGFloat) -> Header

    @State private var selection: Set<Row.ID> = []
    @State private var typed = ""
    /// The songs as an edit leaves them, until the reader shows them so.
    @State private var arranged: [DulcetReaderItem]?
    @State private var titleAboveViewport = false
    @FocusState private var hasKeyboard: Bool

    private typealias Row = DulcetMacPlaylistRow

    private var title: String { window.header?.displayTitle ?? name ?? DulcetStrings.playlistUntitledName }
    private var words: DulcetMacTypedWords { DulcetMacTypedWords(typed) }

    /// Nil while an edit is on its way: the next one is made against what the reader then shows.
    private var edits: DulcetPlaylistEditContext? {
        guard let playlistID, arranged == nil, store.playlistEditor != nil else { return nil }
        return DulcetPlaylistEditContext(window: window, id: playlistID)
    }

    var body: some View {
        let words = words
        let all = Row.rows(of: Row.listed(arranged: arranged, songs: songs, in: window))
        let rows = words.isEmpty ? all : all.filter { words.matches($0.item) }
        GeometryReader { geometry in
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let columns = DulcetMacListColumns(width: geometry.size.width - 2 * inset)
            let insets = EdgeInsets(top: 0, leading: inset - DulcetMetrics.macListRowMargin, bottom: 0,
                                    trailing: inset - DulcetMetrics.macListRowMargin)
            ScrollViewReader { proxy in
                List(selection: $selection) {
                    // One row, so that every other one is as tall as a song: see defaultMinListRowHeight below.
                    VStack(alignment: .leading, spacing: 0) {
                        VStack(alignment: .leading, spacing: DulcetSpacing.md) { header(geometry.size.width) }
                            .padding(.vertical, DulcetSpacing.md)
                        if columns.artist != nil, !all.isEmpty { DulcetMacListHeadings(columns: columns) }
                    }
                    .selectionDisabled()
                    .listRowInsets(insets)
                    .listRowSeparator(.hidden)
                    .listRowBackground(Color.clear)
                    ForEach(rows) { row in
                        song(row, columns: columns, isFirst: row.id == rows.first?.id)
                            .listRowInsets(insets)
                            .listRowSeparator(.hidden)
                            .listRowBackground(Color.clear)
                    }
                    .onMove(perform: words.isEmpty && edits != nil ? { move($0, to: $1) } : nil)
                    if rows.isEmpty, !words.isEmpty {
                        DulcetMacNothingFound(underHeader: true).frame(maxWidth: .infinity).listRowSeparator(.hidden).selectionDisabled()
                    }
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                // What the list takes a row it has not drawn for. Too small, and the scroll bar is wrong and rows slide.
                .environment(\.defaultMinListRowHeight, DulcetMetrics.rowMinHeight(artwork: true))
                .background { DulcetMacListKeepsOwnFill() }
                .background {
                    DulcetMacListKeepsPlace(ids: rows.map(\.id), rowHeight: DulcetMetrics.rowMinHeight(artwork: true),
                                            leading: 1, shows: typed)
                }
                .focused($hasKeyboard)
                .coordinateSpace(name: "dulcet.detail.scroll")
                .onPreferenceChange(DulcetDetailTitleBottom.self) { bottom in
                    if bottom.isFinite { titleAboveViewport = bottom < 0 }
                }
                .contextMenu(forSelectionType: Row.ID.self) { ids in
                    let chosen = rows.filter { ids.contains($0.id) }
                    if !chosen.isEmpty { menu(for: chosen) }
                } primaryAction: { ids in
                    let chosen = rows.filter { ids.contains($0.id) }
                    if !chosen.isEmpty { play(chosen) }
                }
                .dulcetSongShareHost(pointsAtMouse: true)
                .onDeleteCommand(perform: edits == nil ? nil : { remove(rows.filter { selection.contains($0.id) }) })
                .onChange(of: selection) { _, _ in tellSelection(in: rows) }
                .onChange(of: rows.map(\.id)) { _, ids in selection.formIntersection(ids) }
                .onChange(of: all.map(\.id)) { old, new in selection = Row.chosen(selection, from: old, to: new) }
                .onChange(of: window.items) { _, items in
                    if store.songSelection.selected != nil { tellSelection(in: rows) }
                    if items.map(\.id) == arranged?.map(\.id) { arranged = nil }
                }
                .task(id: Reveal(row: store.songSelection.rowToReveal, finds: !words.isEmpty, count: all.count)) {
                    reveal(store.songSelection.rowToReveal, in: rows, of: all, proxy)
                }
            }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetReaderFreshness(window.freshness)
        .dulcetMacTypingGoesToList()
        .dulcetMacFind($typed, title: find)
        .dulcetDetailNavigationTitle(title, visible: titleAboveViewport)
    }

    private func song(_ row: Row, columns: DulcetMacListColumns, isFirst: Bool) -> some View {
        let surface: DulcetTrackRowSurface = !selection.contains(row.id) ? .window
            : hasKeyboard && controlActiveState != .inactive ? .selection : .unfocusedSelection
        return DulcetReaderTrackRow(
            item: row.item, index: window.leadingOffset + row.index + 1, showsIndex: false,
            showsAdder: (window.header?.standing.people ?? 0) > 1,
            macList: DulcetMacListRow(surface: surface, columns: columns, menu: AnyView(menu(for: [row])))
        ) { _ in play(row) }
            .dulcetSongRowSeparator(above: !isFirst, songRowShowingIndex: false, artwork: true)
            .dulcetReaderRow(row.index, in: model)
            .itemProvider { dragged(from: row) }
    }

    // MARK: Playing

    /// Space, Return and the menu bar are for what is selected here.
    private func tellSelection(in rows: [Row]) {
        let chosen = rows.filter { selection.contains($0.id) }
        guard let first = chosen.first else { return store.songSelection.clear() }
        store.songSelection.select(.init(song: first.item.id, index: first.index), menu: { AnyView(menu(for: chosen)) }) { play(chosen) }
    }

    private func play(_ chosen: [Row]) {
        if let row = chosen.first, chosen.count == 1 {
            play(row)
        } else {
            store.play(selected: chosen.map(\.item), sourceName: title, sourceKind: sourceKind, sourceID: sourceID)
        }
    }

    /// The song plays on into the ones after it, as from any list.
    private func play(_ row: Row) {
        guard let track = row.item.playableTrack else { return }
        guard !row.item.isUnavailableOffline else {
            store.librarySession?.post(store.downloadState(for: track) == .missingFile
                ? DulcetStrings.downloadMissingOfflineHint : DulcetStrings.readerPlaysOnReconnect)
            return
        }
        let picked = Row.playback(startingAt: row, arranged: arranged, songs: songs, in: window)
        store.playReaderTracks(picked.tracks, startingAt: track, startIndex: picked.startIndex,
                               sourceKind: sourceKind, sourceID: sourceID, sourceName: title)
    }

    // MARK: Changing one's own playlist

    private func move(_ source: IndexSet, to destination: Int) {
        guard let edits else { return }
        let moved = Row.chosen(selection, moving: source, to: destination, in: window.items)
        make(edits.moves(source, toOffset: destination), leaving: moved.items)
        selection = moved.chosen
    }

    private func remove(_ rows: [Row]) {
        guard let edits, !rows.isEmpty else { return }
        let offsets = IndexSet(rows.map(\.index))
        var items = window.items
        items.remove(atOffsets: offsets)
        make([edits.remove(offsets)], leaving: items)
    }

    private func make(_ edits: [DulcetPlaylistEdit], leaving items: [DulcetReaderItem]) {
        guard let editor = store.playlistEditor, !edits.isEmpty else { return }
        arranged = items
        editor.perform(inOrder: edits, undoManager: undoManager) { isRecorded in
            guard isRecorded else { return arranged = nil }
            // The reader shows it at once. If it shows another list by then, that is the playlist.
            Task {
                try? await Task.sleep(for: .seconds(1))
                arranged = nil
            }
        }
    }

    // MARK: The menu, and dragging to another playlist

    @ViewBuilder private func menu(for rows: [Row]) -> some View {
        if let row = rows.first, rows.count == 1 {
            DulcetMacSongMenu(
                song: row.item,
                queueAddition: row.item.playableTrack.map {
                    DulcetQueueAddition(tracks: [$0], sourceKind: sourceKind, sourceID: sourceID, sourceDisplayName: title)
                },
                onPlay: { play(row) }
            )
        } else {
            DulcetMacSongsMenu(songs: rows.map(\.item), sourceName: title, sourceKind: sourceKind, sourceID: sourceID)
        }
        if edits != nil {
            Section {
                Button(DulcetStrings.playlistRemove, systemImage: "minus.circle") { remove(rows) }
            }
            .dulcetMenuGlyphs()
        }
    }

    /// Every song chosen, when the drag starts on one of them.
    private func dragged(from row: Row) -> NSItemProvider? {
        let rows = selection.contains(row.id) ? Row.rows(of: songs ?? window.items).filter { selection.contains($0.id) } : [row]
        let tracks = rows.compactMap(\.item.playableTrack)
        guard store.playlistEditor != nil, !tracks.isEmpty, tracks.allSatisfy({ store.isSessionItem($0.id) }) else { return nil }
        return DulcetMacPlaylistDrag.provider(for: .songs(
            tracks.map(\.id.rawID), title: tracks.count == 1 ? tracks[0].title : DulcetStrings.trackCount(tracks.count)))
    }

    private struct Reveal: Hashable {
        let row: Row.ID?
        let finds: Bool
        let count: Int
    }

    /// Go to Current Song. A song that Find leaves out is shown once Find is empty again.
    private func reveal(_ id: Row.ID?, in rows: [Row], of all: [Row], _ proxy: ScrollViewProxy) {
        guard !Task.isCancelled, let id, let row = Row.matching(id, in: all) else { return }
        guard rows.contains(where: { $0.id == row.id }) else {
            typed = ""
            return
        }
        proxy.scrollTo(row.id, anchor: .center)
        hasKeyboard = true
        selection = [row.id]
        tellSelection(in: rows)
    }
}

/// The names over the columns.
private struct DulcetMacListHeadings: View {
    let columns: DulcetMacListColumns

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            Text(DulcetMacSongColumn.title.heading).frame(maxWidth: .infinity, alignment: .leading)
            Text(DulcetMacSongColumn.artist.heading).frame(width: columns.artist, alignment: .leading)
            Text(DulcetMacSongColumn.album.heading).frame(width: columns.album, alignment: .leading)
            // The rows' own columns after the album: the download's, the time's and the menu's.
            Color.clear.frame(width: DulcetMetrics.trailingStatusSlotWidth, height: 0)
            ZStack(alignment: .trailing) {
                Text(verbatim: "00:00").font(.subheadline.monospacedDigit()).hidden()
                Text(DulcetMacSongColumn.time.heading)
            }
            .fixedSize()
            .padding(.trailing, DulcetMetrics.macRowMoreButtonSize + DulcetSpacing.xxs)
        }
        .font(.caption.weight(.medium))
        .dulcetForeground(.secondaryTextOnWindow)
        .padding(.bottom, DulcetSpacing.xs)
        .overlay(alignment: .bottom) { Divider() }
        .accessibilityHidden(true)
    }
}
#endif
