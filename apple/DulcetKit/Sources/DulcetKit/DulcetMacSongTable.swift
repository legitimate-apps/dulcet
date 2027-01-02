#if os(macOS)
import AppKit
import SwiftUI

/// A column of the Mac's Songs, and the sorts its heading asks the reader for.
enum DulcetMacSongColumn: String, CaseIterable {
    case title, time, artist, album, genre, plays, lastPlayed

    /// The reader's names for this column's order, smallest first and largest first (§16.9).
    private var sorts: (ascending: String, descending: String) {
        switch self {
        case .title: ("title", "titleDescending")
        case .time: ("time", "timeDescending")
        case .artist: ("artist", "artistDescending")
        case .album: ("album", "albumDescending")
        case .genre: ("genre", "genreDescending")
        case .plays: ("leastPlayed", "mostPlayed")
        case .lastPlayed: ("lastPlayedAscending", "lastPlayed")
        }
    }

    /// The first press on a heading: A to Z, but the song played most or last first.
    private var startsAscending: Bool { self != .plays && self != .lastPlayed }

    var descriptor: NSSortDescriptor { NSSortDescriptor(key: rawValue, ascending: startsAscending) }

    static func sort(for descriptor: NSSortDescriptor) -> String? {
        guard let column = descriptor.key.flatMap(Self.init) else { return nil }
        return descriptor.ascending ? column.sorts.ascending : column.sorts.descending
    }

    static func descriptor(for sort: String) -> NSSortDescriptor? {
        for column in allCases {
            if column.sorts.ascending == sort { return NSSortDescriptor(key: column.rawValue, ascending: true) }
            if column.sorts.descending == sort { return NSSortDescriptor(key: column.rawValue, ascending: false) }
        }
        return nil
    }

    /// Sorts the Sort By menu has no line for: a press on a heading asks for them.
    static func isOnlyInHeadings(_ sort: String) -> Bool {
        descriptor(for: sort) != nil && !["title", "artist", "mostPlayed"].contains(sort)
    }

    /// What the Sort By menu calls such a sort: the heading, with its direction as the arrow shows it.
    static func name(ofSort sort: String) -> String {
        guard let descriptor = descriptor(for: sort), let column = descriptor.key.flatMap(Self.init) else { return sort }
        return descriptor.ascending ? column.heading : DulcetStrings.songColumnReversed(column.heading)
    }

    var heading: String {
        switch self {
        case .title: DulcetStrings.readerSortTitle
        case .time: DulcetStrings.songColumnTime
        case .artist: DulcetStrings.artist
        case .album: DulcetStrings.album
        case .genre: DulcetStrings.songColumnGenre
        case .plays: DulcetStrings.songColumnPlays
        case .lastPlayed: DulcetStrings.songColumnLastPlayed
        }
    }

    fileprivate var widths: (min: CGFloat, ideal: CGFloat, max: CGFloat) {
        switch self {
        // Never so narrow that names are a few letters: a page with less room scrolls sideways, as Music's does.
        case .title: (170, 300, 2_000)
        case .artist, .album: (110, 180, 2_000)
        case .genre: (80, 110, 600)
        case .time, .plays: (44, 56, 80)
        case .lastPlayed: (110, 130, 220)
        }
    }

    fileprivate var isNumber: Bool { self == .time || self == .plays }

    fileprivate func text(for item: DulcetReaderItem) -> String {
        switch self {
        case .title: item.displayTitle
        case .time: item.duration.dulcetDuration
        case .artist: item.artistName ?? String()
        case .album: item.albumTitle ?? String()
        case .genre: item.genre ?? String()
        case .plays: item.playCount.flatMap { $0 > 0 ? $0.formatted() : nil } ?? String()
        case .lastPlayed: item.lastPlayed?.formatted(date: .numeric, time: .shortened) ?? String()
        }
    }
}

/// Songs on the Mac: a table as in Music. A heading sorts wherever the whole library can be sorted and
/// is plain text where it can't; Shift and Command select several songs and their menu acts on them all;
/// Return and a double click play; typed letters go to the name.
struct DulcetMacSongTable: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    /// The reader's window, which can hold a part of the list. My Library's songs are all here and have none.
    private let model: DulcetLibraryWindowModel?
    private let window: DulcetLibraryWindow?
    private let items: [DulcetReaderItem]
    private let order: DulcetSongsOrder?
    /// The list whose order a heading changes.
    private let category: String
    /// What the queue says it plays from.
    private let sourceName: String
    private let typed: String
    private let showsWholeList: Bool
    @ScaledMetric(relativeTo: .callout) private var rowHeight = DulcetMetrics.macSongTableRowHeight
    @ScaledMetric(relativeTo: .callout) private var fontSize = DulcetMetrics.macSongTableFontSize

    /// `found` holds the window's songs that the typed words are in, while something is typed.
    /// `showsWholeList`: the table is as long as the server's list, and a row is empty until it is read.
    init(model: DulcetLibraryWindowModel, window: DulcetLibraryWindow, sourceName: String,
         found: [DulcetReaderItem]? = nil, typed: String = "", showsWholeList: Bool = false) {
        self.showsWholeList = showsWholeList
        self.model = model
        self.window = window
        items = found ?? window.items
        order = window.songsOrder
        category = "songs"
        self.sourceName = sourceName
        self.typed = typed
    }

    /// Songs that are all here, in the order chosen for `category`.
    init(songs: [DulcetReaderItem], sort: String, category: String, sourceName: String, typed: String = "") {
        showsWholeList = false
        model = nil
        window = nil
        items = songs
        order = DulcetSongsOrder(shown: sort, choosable: true, whole: true)
        self.category = category
        self.sourceName = sourceName
        self.typed = typed
    }

    var body: some View {
        GeometryReader { geometry in
            DulcetMacSongTableView(
                model: model,
                window: window,
                items: items,
                wholeCount: showsWholeList ? window?.rowsInWholeList : nil,
                order: order,
                category: category,
                typed: typed,
                anchorRequest: model?.anchorRequest,
                store: store,
                sourceName: sourceName,
                marks: .init(playing: store.snapshot.nowPlaying?.current.id,
                             isPlaying: store.snapshot.nowPlaying?.isPlaying == true,
                             downloads: store.downloadStateRevision,
                             library: model == nil || !store.libraryIsPicked ? nil : store.librarySession.map {
                                 .init(readAt: $0.myLibrary.lastReadAt, albums: $0.myLibrary.albums.count, songs: $0.myLibrary.songs.count)
                             }),
                songToReveal: store.songSelection.songToReveal,
                rowHeight: rowHeight.rounded(),
                fontSize: fontSize,
                dynamicTypeSize: dynamicTypeSize,
                // The rows go on under the player bar, and the last one still scrolls clear of it.
                bottomInset: geometry.safeAreaInsets.bottom
            )
            .ignoresSafeArea(.container, edges: .bottom)
        }
    }
}

/// What a row shows besides the song itself.
private struct DulcetMacSongMarks: Equatable {
    var playing: DulcetProviderItemID?
    var isPlaying = false
    var downloads = 0
    /// Set on a list of the server's: its rows say what is in My Library and add to it.
    var library: Library?

    /// Another reading of My Library can change any row's mark.
    struct Library: Equatable {
        var readAt: Date?
        var albums = 0
        var songs = 0
    }
}

private struct DulcetMacSongTableView: NSViewRepresentable {
    let model: DulcetLibraryWindowModel?
    let window: DulcetLibraryWindow?
    let items: [DulcetReaderItem]
    let wholeCount: Int?
    let order: DulcetSongsOrder?
    let category: String
    let typed: String
    let anchorRequest: DulcetListAnchorRequest?
    let store: DulcetPresentationStore
    let sourceName: String
    let marks: DulcetMacSongMarks
    let songToReveal: DulcetProviderItemID?
    let rowHeight: CGFloat
    let fontSize: CGFloat
    let dynamicTypeSize: DynamicTypeSize
    let bottomInset: CGFloat

    func makeCoordinator() -> DulcetMacSongTableCoordinator {
        DulcetMacSongTableCoordinator(model: model, store: store)
    }

    func makeNSView(context: Context) -> NSScrollView {
        let table = DulcetMacSongNSTableView()
        table.style = .fullWidth
        table.usesAlternatingRowBackgroundColors = true
        table.allowsMultipleSelection = true
        table.allowsColumnSelection = false
        table.columnAutoresizingStyle = .uniformColumnAutoresizingStyle
        table.intercellSpacing = NSSize(width: DulcetSpacing.sm, height: 0)
        table.setDraggingSourceOperationMask(.copy, forLocal: true)
        table.setDraggingSourceOperationMask([], forLocal: false)
        for column in DulcetMacSongColumn.allCases {
            let tableColumn = NSTableColumn(identifier: .init(column.rawValue))
            tableColumn.title = column.heading
            tableColumn.headerCell.alignment = column.isNumber ? .right : .left
            (tableColumn.minWidth, tableColumn.width, tableColumn.maxWidth) = column.widths
            // A narrower page takes its width from the words, not from the numbers.
            if column.isNumber { tableColumn.resizingMask = .userResizingMask }
            table.addTableColumn(tableColumn)
        }
        // The columns keep the widths and the order the person gives them, and which ones are shown.
        table.autosaveName = "dulcet.mac.songs.columns"
        table.autosaveTableColumns = true
        let columns = NSMenu()
        columns.delegate = context.coordinator
        table.headerView?.menu = columns
        table.allowsTypeSelect = false
        table.setAccessibilityIdentifier("dulcet.songs.table")
        table.setAccessibilityLabel(DulcetStrings.librarySongs)

        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.hasHorizontalScroller = true
        scroll.autohidesScrollers = true
        scroll.automaticallyAdjustsContentInsets = false
        scroll.documentView = table
        context.coordinator.attach(table, in: scroll)
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        if scroll.contentInsets.bottom != bottomInset {
            scroll.contentInsets = NSEdgeInsets(top: 0, left: 0, bottom: bottomInset, right: 0)
            scroll.scrollerInsets = NSEdgeInsets(top: 0, left: 0, bottom: 0, right: 0)
        }
        let coordinator = context.coordinator
        coordinator.isCovered = !context.environment.isEnabled
        coordinator.sourceName = sourceName
        coordinator.category = category
        coordinator.dynamicTypeSize = dynamicTypeSize
        coordinator.show(window, items: items, wholeCount: wholeCount, order: order, typed: typed, marks: marks, rowHeight: rowHeight, fontSize: fontSize)
        coordinator.follow(anchorRequest)
        coordinator.reveal(songToReveal)
    }

    static func dismantleNSView(_ scroll: NSScrollView, coordinator: DulcetMacSongTableCoordinator) {
        coordinator.detach()
    }
}

@MainActor
final class DulcetMacSongTableCoordinator: NSObject, NSTableViewDataSource, NSTableViewDelegate, NSMenuDelegate {
    private let model: DulcetLibraryWindowModel?
    private let store: DulcetPresentationStore
    fileprivate var sourceName = String()
    fileprivate var category = "songs"
    fileprivate var dynamicTypeSize = DynamicTypeSize.large

    /// The player covers the page: Return and Delete are not for a table nobody sees. It has the keyboard back after.
    fileprivate var isCovered = false {
        didSet {
            guard isCovered != oldValue, let table, let window = table.window else { return }
            if isCovered {
                hadKeyboard = window.firstResponder === table
                if hadKeyboard { window.makeFirstResponder(nil) }
            } else if hadKeyboard {
                window.makeFirstResponder(table)
            }
        }
    }
    private weak var removalSheet: NSWindow?
    private var hadKeyboard = false
    private weak var table: DulcetMacSongNSTableView?
    private weak var scroll: NSScrollView?
    private let menuHost = DulcetMacSongMenuHost(rootView: AnyView(EmptyView()))
    private var window: DulcetLibraryWindow?
    private var order: DulcetSongsOrder?
    private var typed = String()
    private var items: [DulcetReaderItem] = []
    /// The rows of the whole list, of which `items` are those from `firstRow` on. Nil when they are all the rows.
    private var wholeCount: Int?
    private var firstRow = 0
    /// Another order was chosen, and its rows are not here yet.
    private var startsOver = false
    /// Waits for the table to rest on rows that are not read.
    private var rest: Task<Void, Never>?
    /// The rows last asked for, and the window they were missing from: a read that failed is not asked for in a loop.
    private var askedRows: (rows: Range<Int>, firstRow: Int, count: Int)?
    private var marks = DulcetMacSongMarks()
    private var fontSize: CGFloat = 0
    private var followed: DulcetListAnchorRequest?
    private var revealed: DulcetProviderItemID?
    /// The table is being changed to match the reader, so what it reports is not the person's.
    private var isMatching = false
    private var fittedWidth: CGFloat = 0
    /// A name typed for a song that is not read yet. It lies between two rows, which every part read brings closer.
    private struct SoughtName {
        let name: String
        /// Nil until the reader has found the letter.
        var low: Int?
        var high = Int.max
        var step = 200
        var readsLeft = 12
    }
    private var sought: SoughtName?
    private var giveUp: Task<Void, Never>?
    /// What a press on + or the check asked for, drawn until My Library says the same.
    private var asked: [DulcetProviderItemID: Bool] = [:]

    init(model: DulcetLibraryWindowModel?, store: DulcetPresentationStore) {
        self.model = model
        self.store = store
    }

    fileprivate func attach(_ table: DulcetMacSongNSTableView, in scroll: NSScrollView) {
        self.table = table
        self.scroll = scroll
        table.dataSource = self
        table.delegate = self
        table.target = self
        table.doubleAction = #selector(doubleClicked)
        table.onShown = { [weak self] in self?.tellKeptSelection() }
        table.onReturn = { [weak self] in self?.playSelection() }
        table.onName = { [weak self] in self?.go(toName: $0) }
        table.canDelete = { [weak self] in self?.removable.isEmpty == false }
        table.onDelete = { [weak self] in self?.askToRemove() }
        table.menuForRow = { [weak self] row, event in self?.menu(forRow: row, event: event) }
        scroll.addSubview(menuHost, positioned: .below, relativeTo: nil)
        store.songSelection.tableHolds = { [weak self] song in self?.items.contains { $0.id == song } ?? false }
        scroll.contentView.postsBoundsChangedNotifications = true
        scroll.contentView.postsFrameChangedNotifications = true
        NotificationCenter.default.addObserver(self, selector: #selector(resized),
                                               name: NSView.frameDidChangeNotification, object: scroll.contentView)
        NotificationCenter.default.addObserver(self, selector: #selector(scrolled),
                                               name: NSView.boundsDidChangeNotification, object: scroll.contentView)
        NotificationCenter.default.addObserver(self, selector: #selector(stopSeeking),
                                               name: NSScrollView.willStartLiveScrollNotification, object: scroll)
        NotificationCenter.default.addObserver(self, selector: #selector(letGo),
                                               name: NSScrollView.didEndLiveScrollNotification, object: scroll)
    }

    /// Selected songs that left with their rows, or with the whole table, are no longer selected for the menu bar either.
    private func forgetSelection(of songs: Set<DulcetProviderItemID>) {
        // Not while the page is being drawn.
        Task { [store] in
            if let selected = store.songSelection.selected, songs.contains(selected.song) { store.songSelection.clear() }
        }
    }

    fileprivate func detach() {
        if let removalSheet { removalSheet.sheetParent?.endSheet(removalSheet, returnCode: .cancel) }
        forgetSelection(of: Set(table?.selectedRowIndexes.compactMap { item(at: $0)?.id } ?? []))
        rest?.cancel()
        giveUp?.cancel()
        NotificationCenter.default.removeObserver(self)
        menuHost.rootView = AnyView(EmptyView())
        store.songSelection.tableHolds = nil
    }

    // MARK: Following the reader

    private var rowCount: Int { wholeCount ?? items.count }

    /// The song in a row; nil for one that is not read yet.
    private func item(at row: Int) -> DulcetReaderItem? {
        items.indices.contains(row - firstRow) ? items[row - firstRow] : nil
    }

    private func row(of song: DulcetProviderItemID) -> Int? {
        items.row(of: song, firstRow: firstRow)
    }

    fileprivate func show(_ window: DulcetLibraryWindow?, items: [DulcetReaderItem], wholeCount: Int?, order: DulcetSongsOrder?, typed: String,
                          marks: DulcetMacSongMarks, rowHeight: CGFloat, fontSize: CGFloat) {
        guard let table else { return }
        isMatching = true
        defer { isMatching = false }
        let redraws = self.marks != marks || self.fontSize != fontSize
        self.marks = marks
        self.fontSize = fontSize
        if table.rowHeight != rowHeight { table.rowHeight = rowHeight }

        // A window says itself when it changed; a list without one is compared.
        if self.window != window || self.typed != typed || self.order != order || self.wholeCount != wholeCount
            || (window == nil && self.items != items) {
            if (self.order != nil && self.order?.shown != order?.shown) || self.typed != typed { startsOver = true }
            self.window = window
            self.order = order
            self.typed = typed
            showSort(order)
            place(items, wholeCount: wholeCount)
            if sought?.low != nil { Task { [weak self] in self?.seekOn() } }
        }
        if redraws { redrawVisibleRows() }
        // The rows in view can change without a scroll: a first page, a taller window, a new sort.
        Task { [weak self] in self?.scrolled() }
    }

    /// The arrow stands on the column the rows are in the order of, whoever chose it. Where no other
    /// order can be had, the headings can't be pressed.
    private func showSort(_ order: DulcetSongsOrder?) {
        guard let table else { return }
        let shown = order.flatMap { DulcetMacSongColumn.descriptor(for: $0.shown) }
        let choosable = order?.choosable == true
        for column in table.tableColumns {
            guard let kind = DulcetMacSongColumn(rawValue: column.identifier.rawValue) else { continue }
            column.sortDescriptorPrototype = choosable ? kind.descriptor : nil
            let isShown = shown?.key == kind.rawValue
            table.setIndicatorImage(isShown ? NSImage(named: shown?.ascending == true
                ? "NSAscendingSortIndicator" : "NSDescendingSortIndicator") : nil, in: column)
            if isShown { table.highlightedTableColumn = column }
        }
        if shown == nil { table.highlightedTableColumn = nil }
        table.sortDescriptors = choosable ? [shown].compactMap { $0 } : []
    }

    /// Rows that arrive, leave or move keep the row at the top of the page where it is, and the songs
    /// that were selected selected. A new sort starts from its top, or from the selected song.
    private func place(_ updated: [DulcetReaderItem], wholeCount: Int?) {
        guard let table, let scroll else { return }
        let updatedFirst = wholeCount == nil ? 0 : window?.leadingOffset ?? 0
        let sameSongs = items.count == updated.count && zip(items, updated).allSatisfy { $0.id == $1.id }
        if sameSongs, firstRow == updatedFirst, rowCount == wholeCount ?? updated.count {
            self.wholeCount = wholeCount
            let changed = IndexSet(items.indices.filter { items[$0] != updated[$0] })
            items = updated
            let visible = IndexSet(integersIn: Range(table.rows(in: table.visibleRect)) ?? 0..<0)
            table.reloadData(forRowIndexes: IndexSet(changed.map { $0 + firstRow }).intersection(visible),
                             columnIndexes: IndexSet(table.tableColumns.indices))
            return
        }
        let startsOver = startsOver
        self.startsOver = false
        let selected = Set(table.selectedRowIndexes.compactMap { item(at: $0)?.id })
        let origin = scroll.contentView.bounds.minY
        let top = table.row(at: NSPoint(x: 1, y: origin + headerHeight + 1))
        let held = startsOver || top <= 0 ? nil : item(at: top).map { (id: $0.id, offset: origin - table.rect(ofRow: top).minY) }
        items = updated
        firstRow = updatedFirst
        self.wholeCount = wholeCount
        table.reloadData()
        guard !selected.isEmpty || held != nil || startsOver else { return }
        var selection = IndexSet()
        var heldRow: Int?
        for (index, item) in items.enumerated() {
            if selected.contains(item.id) { selection.insert(index + firstRow) }
            if item.id == held?.id { heldRow = index + firstRow }
        }
        table.selectRowIndexes(selection, byExtendingSelection: false)
        if selection.isEmpty {
            forgetSelection(of: selected)
        } else {
            // Matching suppresses the delegate. A filter may have left only part of the selection.
            Task { [weak self] in
                guard let self, !isCovered, let row = store.songSelection.selected, selected.contains(row.song) else { return }
                tellSelection()
            }
        }
        if let held, let heldRow {
            moveTop(to: table.rect(ofRow: heldRow).minY + held.offset)
        } else if startsOver {
            if let first = selection.first { scrollToMiddle(first) } else { moveTop(to: -headerHeight) }
        }
    }

    /// No further than the last row at the bottom.
    private func moveTop(to wanted: CGFloat) {
        guard let scroll, let table else { return }
        let last = table.bounds.height + scroll.contentInsets.bottom - scroll.contentView.bounds.height
        let y = max(-headerHeight, min(wanted, last))
        scroll.contentView.scroll(to: NSPoint(x: scroll.contentView.bounds.minX, y: y))
        scroll.reflectScrolledClipView(scroll.contentView)
    }

    /// What of the clip view the headings cover.
    private var headerHeight: CGFloat {
        guard let scroll else { return 0 }
        return scroll.contentView.contentInsets.top
    }

    private func redrawVisibleRows() {
        guard let table else { return }
        let rows = Range(table.rows(in: table.visibleRect)) ?? 0..<0
        table.reloadData(forRowIndexes: IndexSet(integersIn: rows), columnIndexes: IndexSet(table.tableColumns.indices))
    }

    /// The scroller was let go: the rows it stands on are read at once.
    @objc private func letGo() { readShownRows(rests: true) }

    @objc private func scrolled() { readShownRows(rests: false) }

    private func readShownRows(rests: Bool) {
        guard let table, let rows = Range(table.rows(in: table.visibleRect)), !rows.isEmpty else { return }
        model?.showsRows((rows.lowerBound - firstRow)..<(rows.upperBound - firstRow))
        readWhereItRests(rows, rests: rests)
    }

    /// Dragged or jumped to rows that are not read, the table waits until it rests there and has them read.
    /// Next to rows that are here the window grows by itself.
    private func readWhereItRests(_ rows: Range<Int>, rests: Bool) {
        // The rows on the way to a typed name are read by that.
        guard wholeCount != nil, sought == nil else { return forgetRest() }
        let loaded = firstRow..<firstRow + items.count
        if rows.overlaps(loaded) {
            // Back before the rows asked for came: the reader is to stay here.
            if let askedRows, askedRows.firstRow == firstRow, askedRows.count == items.count {
                model?.jumpToPositions(rows.clamped(to: loaded))
            }
            return forgetRest()
        }
        if let askedRows, askedRows == (rows, firstRow, items.count) { return }
        rest?.cancel()
        rest = Task { [weak self] in
            if !rests { try? await Task.sleep(for: .milliseconds(120)) }
            guard !Task.isCancelled, let self else { return }
            self.askedRows = (rows, self.firstRow, self.items.count)
            self.model?.jumpToPositions(rows)
        }
    }

    private func forgetRest() {
        rest?.cancel()
        rest = nil
        askedRows = nil
    }

    /// The columns fill the page, and all of them stay in view when it gets narrower.
    @objc private func resized() {
        guard let width = scroll?.contentView.bounds.width, width > 0, width != fittedWidth else { return }
        fittedWidth = width
        // The page is still being laid out here, and its scrollers change the width once more.
        Task { [weak self] in self?.fitColumns() }
    }

    private func fitColumns() {
        guard let table, let scroll else { return }
        table.sizeToFit()
        // AppKit leaves the columns half a point wider than the page, which keeps a sideways scroller
        // (macOS 27.3): whole points, and what is left goes to the first column.
        for column in table.tableColumns { column.width = column.width.rounded(.down) }
        let last = table.tableColumns.lastIndex { !$0.isHidden } ?? 0
        let left = scroll.contentView.bounds.width - table.rect(ofColumn: last).maxX
        if left > 0, left < CGFloat(table.numberOfColumns) { table.tableColumns.first?.width += left }
        scroll.tile()
        scrolled()
    }

    /// The menu on the headings: which columns the table has. Every song keeps its title.
    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        guard let table else { return }
        for column in table.tableColumns where column.identifier.rawValue != DulcetMacSongColumn.title.rawValue {
            let item = NSMenuItem(title: column.title, action: #selector(showOrHideColumn), keyEquivalent: String())
            item.target = self
            item.representedObject = column
            item.state = column.isHidden ? .off : .on
            menu.addItem(item)
        }
    }

    @objc private func showOrHideColumn(_ item: NSMenuItem) {
        guard let column = item.representedObject as? NSTableColumn else { return }
        column.isHidden.toggle()
        fitColumns()
    }

    /// Goes to a letter the reader found. Holding a place is this table's own work.
    fileprivate func follow(_ request: DulcetListAnchorRequest?) {
        guard let request, request.isChosen, request != followed, let table, let row = row(of: request.id) else { return }
        followed = request
        moveTop(to: table.rect(ofRow: row).minY - headerHeight)
        if sought != nil {
            sought?.low = row
            seekOn()
        }
    }

    /// Go to Current Song.
    fileprivate func reveal(_ song: DulcetProviderItemID?) {
        guard song != revealed else { return }
        guard let song else { revealed = nil; return }
        guard let table, let row = row(of: song) else { return }
        revealed = song
        // Selecting tells the store, which must not change while the page is being drawn.
        Task { [weak self, weak table] in
            guard let self, let table, self.item(at: row)?.id == song else { return }
            table.selectRowIndexes([row], byExtendingSelection: false)
            self.scrollToMiddle(row)
            table.window?.makeFirstResponder(table)
        }
    }

    private func scrollToMiddle(_ row: Int) {
        guard let table, let scroll else { return }
        let shown = scroll.contentView.bounds.height - headerHeight - scroll.contentInsets.bottom
        moveTop(to: table.rect(ofRow: row).midY - shown / 2 - headerHeight)
    }

    // MARK: Rows

    func numberOfRows(in tableView: NSTableView) -> Int { rowCount }

    func tableView(_ tableView: NSTableView, viewFor tableColumn: NSTableColumn?, row: Int) -> NSView? {
        guard let column = tableColumn.flatMap({ DulcetMacSongColumn(rawValue: $0.identifier.rawValue) }),
              let item = item(at: row) else { return nil }
        let identifier = NSUserInterfaceItemIdentifier("cell.\(column.rawValue)")
        let cell = tableView.makeView(withIdentifier: identifier, owner: nil) as? DulcetMacSongCell ?? DulcetMacSongCell()
        cell.identifier = identifier
        let track = item.playableTrack
        cell.show(column.text(for: item), isNumber: column.isNumber, fontSize: fontSize,
                  isAvailable: track != nil && !item.isUnavailableOffline)
        if column == .title {
            cell.showMarks(playing: marks.playing == item.id ? (marks.isPlaying ? .playing : .paused) : nil,
                           download: track.map(store.downloadState(for:)) ?? .notDownloaded)
            cell.showLibrary(isAdded: isAdded(item), of: item.displayTitle) { [weak self] in self?.toggleLibrary(item) }
        }
        return cell
    }

    /// Whether a song of the server's is in My Library; nil in a list that does not say it.
    private func isAdded(_ item: DulcetReaderItem) -> Bool? {
        guard marks.library != nil, let session = store.librarySession, let target = item.favouriteTarget else { return nil }
        let isAdded = session.myLibraryMembership(target, albumRawID: item.albumID?.rawID) == .added
        if asked[item.id] == isAdded { asked[item.id] = nil }
        return asked[item.id] ?? isAdded
    }

    private func toggleLibrary(_ item: DulcetReaderItem) {
        guard let isAdded = isAdded(item), let session = store.librarySession, let target = item.favouriteTarget,
              session.setMyLibraryMembership(target, added: !isAdded, albumRawID: item.albumID?.rawID) else { return }
        asked[item.id] = !isAdded
        redrawVisibleRows()
        Task { [weak self] in
            // A change the Library never takes, such as one the server refused, shows as it is.
            try? await Task.sleep(for: .seconds(5))
            guard let self, self.asked.removeValue(forKey: item.id) != nil else { return }
            self.redrawVisibleRows()
        }
    }

    func tableView(_ tableView: NSTableView, rowViewForRow row: Int) -> NSTableRowView? {
        let view = DulcetMacSongRowView()
        view.setAccessibilityHidden(item(at: row) == nil)
        return view
    }

    func tableView(_ tableView: NSTableView, selectionIndexesForProposedSelection proposed: IndexSet) -> IndexSet {
        wholeCount == nil ? proposed : proposed.intersection(IndexSet(integersIn: firstRow..<firstRow + items.count))
    }

    // MARK: Choosing and playing

    func tableViewSelectionDidChange(_ notification: Notification) {
        if !isMatching { tellSelection() }
    }

    /// The rows chosen before another page was opened from here are still chosen, and a click on one of them changes nothing for AppKit.
    private func tellKeptSelection() {
        guard let table, table.window != nil, !isCovered, store.songSelection.selected == nil, !table.selectedRowIndexes.isEmpty else { return }
        tellSelection()
    }

    private func tellSelection() {
        guard let table else { return }
        guard let first = table.selectedRowIndexes.first, let song = item(at: first) else {
            store.songSelection.clear()
            return
        }
        store.songSelection.select(.init(song: song.id, index: first), menu: { [weak self] in
            // Read when asked for: a song's row can have changed since the click.
            AnyView(self?.menu(for: self?.table?.selectedRowIndexes.compactMap { self?.item(at: $0) } ?? []))
        }) { [weak self] in self?.playSelection() }
    }

    func tableView(_ tableView: NSTableView, sortDescriptorsDidChange oldDescriptors: [NSSortDescriptor]) {
        guard !isMatching, let sort = tableView.sortDescriptors.first.flatMap(DulcetMacSongColumn.sort(for:)) else { return }
        store.librarySession?.setLibraryCategory(category, sort: sort)
    }

    @objc private func doubleClicked() {
        guard let row = table?.clickedRow, row >= 0 else { return }
        play(row)
    }

    private func playSelection() {
        guard let rows = table?.selectedRowIndexes, let row = rows.first else { return }
        if rows.count > 1 {
            store.play(selected: rows.compactMap(item(at:)), sourceName: sourceName)
        } else {
            play(row)
        }
    }

    /// The song plays on into the ones after it, as from any list.
    private func play(_ row: Int) {
        guard let song = item(at: row), let track = song.playableTrack else { return }
        guard !song.isUnavailableOffline else {
            store.librarySession?.post(store.downloadState(for: track) == .missingFile
                ? DulcetStrings.downloadMissingOfflineHint : DulcetStrings.readerPlaysOnReconnect)
            return
        }
        let offset = row - firstRow
        if typed.isEmpty, let model, let window {
            store.playSong(track, in: window, of: model.query, sourceName: sourceName, at: offset)
        } else if typed.isEmpty, category == DulcetMacMyLibrarySongsPage.category {
            let picked = items.playableStarting(at: offset)
            store.playSong(track, inMyLibrary: picked.tracks, sourceName: sourceName, at: picked.startIndex)
        } else if !typed.isEmpty {
            let picked = items.playableStarting(at: offset)
            let run = picked.startIndex.map { picked.tracks.songsRun(aroundIndex: $0) }
            store.playReaderTracks(run?.tracks ?? picked.tracks.songsRun(around: track), startingAt: track,
                                   startIndex: run?.startIndex, sourceKind: .library, sourceID: nil, sourceName: sourceName)
        } else {
            let picked = items.playableStarting(at: offset)
            store.playReaderTracks(picked.tracks, startingAt: track, startIndex: picked.startIndex,
                                   sourceKind: .library, sourceID: nil, sourceName: sourceName)
        }
    }

    // MARK: Taking out of My Library

    /// The selected songs, where they are My Library's own list and can all leave alone.
    private var removable: [DulcetReaderItem] {
        guard category == DulcetMacMyLibrarySongsPage.category, let table, let session = store.librarySession else { return [] }
        let songs = table.selectedRowIndexes.compactMap(item(at:))
        return session.canRemoveFromMyLibrary(songs) ? songs : []
    }

    /// Delete asks first, as in Music: the key is easily hit.
    private func askToRemove() {
        let songs = removable
        guard let window = table?.window, let first = songs.first else { return }
        let alert = NSAlert()
        alert.messageText = songs.count == 1
            ? DulcetStrings.removeFromLibraryQuestion(first.displayTitle) : DulcetStrings.removeFromLibraryQuestion(songs.count)
        alert.addButton(withTitle: DulcetStrings.remove)
        alert.addButton(withTitle: DulcetStrings.cancel)
        removalSheet = alert.window
        alert.beginSheetModal(for: window) { [weak store, dialogs = store.playlistDialogs] answer in
            guard answer == .alertFirstButtonReturn, store?.playlistDialogs === dialogs else { return }
            store?.librarySession?.removeFromMyLibrary(songs)
        }
    }

    // MARK: Dragging to a playlist

    func tableView(_ tableView: NSTableView, pasteboardWriterForRow row: Int) -> (any NSPasteboardWriting)? {
        guard let track = item(at: row)?.playableTrack,
              store.playlistEditor != nil, store.isSessionItem(track.id) else { return nil }
        return DulcetMacPlaylistDrag.pasteboardItem()
    }

    func tableView(_ tableView: NSTableView, draggingSession session: NSDraggingSession, willBeginAt screenPoint: NSPoint,
                   forRowIndexes rows: IndexSet) {
        let tracks = rows.compactMap { item(at: $0)?.playableTrack }
        let title = tracks.count == 1 ? tracks[0].title : DulcetStrings.trackCount(tracks.count)
        DulcetMacPlaylistDrag.begin(.songs(tracks.map(\.id.rawID), title: title))
    }

    // MARK: Typing a name

    /// Goes to the first song of the name typed so far. A long list is read a part at a time: the reader finds the
    /// letter, and from there a part here and there is read until the name's place is among the rows.
    fileprivate func go(toName name: String) {
        stopSeeking()
        if let row = firstSong(named: name, in: 0..<rowCount) { return choose(row) }
        guard let window, window.growsAtEnd || window.leadingOffset > 0, let letter = name.first,
              DulcetCatalogIndex.isAvailable(for: .songs, songsSort: window.songsOrder?.shown ?? "title") else { return }
        sought = SoughtName(name: name)
        // Without an answer the rows in view are read again.
        giveUp = Task { [weak self] in
            try? await Task.sleep(for: .seconds(5))
            guard !Task.isCancelled, let self else { return }
            self.stopSeeking()
            self.readShownRows(rests: false)
        }
        model?.jumpToLetter(letter.isLetter ? String(letter).folding(options: .diacriticInsensitive, locale: nil).uppercased() : "#")
    }

    private func seekOn() {
        guard var next = sought, let low = next.low, let first = items.first, let last = items.last else { return }
        if let row = firstSong(named: next.name, in: 0..<rowCount) { return choose(row) }
        func comesBefore(_ title: String) -> Bool {
            title.compare(next.name, options: [.caseInsensitive, .diacriticInsensitive]) == .orderedAscending
        }
        let loaded = firstRow..<firstRow + items.count
        if comesBefore(last.displayTitle) {
            next.low = max(low, loaded.upperBound)
        } else if !comesBefore(first.displayTitle), loaded.lowerBound > low {
            next.high = min(next.high, loaded.lowerBound)
        } else {
            // No song has this name: the one that comes after it.
            return choose(firstRow + (items.firstIndex { !comesBefore($0.displayTitle) } ?? items.count - 1))
        }
        let (from, end) = (next.low ?? low, min(next.high, rowCount))
        guard from < end, next.readsLeft > 0 else { return choose(min(max(from, firstRow), loaded.upperBound - 1)) }
        let row = next.high == Int.max ? min(from + next.step, end - 1) : max(from, (from + end) / 2 - 50)
        next.step *= 3
        next.readsLeft -= 1
        sought = next
        model?.jumpToPositions(row..<row + 1)
    }

    private func choose(_ row: Int) {
        stopSeeking()
        guard let table else { return }
        table.selectRowIndexes([row], byExtendingSelection: false)
        if !table.rows(in: table.visibleRect.insetBy(dx: 0, dy: table.rowHeight)).contains(row) { scrollToMiddle(row) }
    }

    @objc private func stopSeeking() {
        sought = nil
        giveUp?.cancel()
        giveUp = nil
    }

    private func firstSong(named typed: String, in rows: Range<Int>) -> Int? {
        let options: String.CompareOptions = [.anchored, .caseInsensitive, .diacriticInsensitive]
        return rows.clamped(to: firstRow..<firstRow + items.count).first { item(at: $0)?.displayTitle.range(of: typed, options: options) != nil }
    }

    // MARK: The menu

    @ViewBuilder private func menu(for songs: [DulcetReaderItem]) -> some View {
        if let song = songs.first, songs.count == 1 {
            DulcetMacSongMenu(song: song) { [weak self] in
                guard let self, let row = row(of: song.id), table?.selectedRowIndexes.contains(row) == true else { return }
                play(row)
            }
        } else {
            DulcetMacSongsMenu(songs: songs, sourceName: sourceName)
        }
    }

    /// The menu of every selected song when the click is on one of them, else of the song clicked.
    private func menu(forRow row: Int, event: NSEvent) -> NSMenu? {
        guard let table, let scroll, item(at: row) != nil else { return nil }
        if !table.selectedRowIndexes.contains(row) { table.selectRowIndexes([row], byExtendingSelection: false) }
        menuHost.frame = scroll.bounds
        let songs = table.selectedRowIndexes.compactMap(item(at:))
        menuHost.rootView = AnyView(
            Color.clear.contentShape(Rectangle())
                .contextMenu { menu(for: songs) }
                .dulcetSongShareHost(area: menuHost.convert(table.rect(ofRow: row), from: table))
                .environment(store)
                .dynamicTypeSize(dynamicTypeSize)
        )
        menuHost.layoutSubtreeIfNeeded()
        return menuHost.menu(like: event)
    }
}

/// Carries SwiftUI's menu for the table to open. It draws nothing and takes no clicks.
private final class DulcetMacSongMenuHost: NSHostingView<AnyView> {
    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    func menu(like event: NSEvent) -> NSMenu? {
        NSEvent.mouseEvent(
            with: event.type, location: convert(NSPoint(x: bounds.midX, y: bounds.midY), to: nil),
            modifierFlags: event.modifierFlags, timestamp: event.timestamp, windowNumber: event.windowNumber,
            context: nil, eventNumber: event.eventNumber, clickCount: event.clickCount, pressure: event.pressure
        ).flatMap(menu(for:))
    }
}

/// One song's menu, the one its row has in every other list.
struct DulcetMacSongMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let song: DulcetReaderItem
    var queueAddition: DulcetQueueAddition? = nil
    let onPlay: () -> Void

    var body: some View {
        if let track = song.playableTrack {
            DulcetTrackMenuItems(
                track: track.replacingDownloadState(store.downloadState(for: track)),
                onPlay: song.isUnavailableOffline ? nil : onPlay, queueAddition: queueAddition, offersAlbum: true,
                publishedRating: song.rating, onDownload: store.downloadAction(for: track), onNavigate: {},
                unavailableOffline: song.isUnavailableOffline
            )
        } else if let target = song.favouriteTarget {
            DulcetMyLibraryButton(target: target, albumRawID: song.albumID?.rawID, menu: true)
        }
    }
}

extension [DulcetReaderItem] {
    func row(of song: DulcetProviderItemID, firstRow: Int) -> Int? {
        firstIndex { $0.id == song }.map { $0 + firstRow }
    }

    var playableNow: [DulcetTrack] { filter { !$0.isUnavailableOffline }.compactMap(\.playableTrack) }
}

extension DulcetPresentationStore {
    /// Several songs chosen play by themselves, from the menu as from Return, without those between them.
    func play(selected songs: [DulcetReaderItem], sourceName: String, sourceKind: DulcetPlaybackQueueSourceKind = .library,
              sourceID: DulcetProviderItemID? = nil) {
        let tracks = songs.playableNow
        guard !tracks.isEmpty else {
            librarySession?.post(DulcetStrings.readerPlaysOnReconnect)
            return
        }
        playReaderTracks(tracks, sourceKind: sourceKind, sourceID: sourceID, sourceName: sourceName)
    }
}

/// The menu of several selected songs. Each action is for all of them.
struct DulcetMacSongsMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let songs: [DulcetReaderItem]
    let sourceName: String
    var sourceKind = DulcetPlaybackQueueSourceKind.library
    var sourceID: DulcetProviderItemID? = nil

    // A selection can be thousands of songs, and the menu bar asks at each change of it. So the menu asks only
    // what it needs to show an action, most often answered by the first song, and an action finds its songs itself.
    var body: some View {
        Group {
            Section {
                if songs.contains(where: { !$0.isUnavailableOffline && $0.kind == .track }) {
                    Button(DulcetStrings.play, systemImage: "play") {
                        store.play(selected: songs, sourceName: sourceName, sourceKind: sourceKind, sourceID: sourceID)
                    }
                    if store.queueEditingEnabled {
                        Button(DulcetStrings.playNext, systemImage: "text.line.first.and.arrowtriangle.forward") {
                            DulcetQueueInsertionMenuItems.playNext(addition, in: store)
                        }
                        Button(DulcetStrings.addToQueue, systemImage: "text.line.last.and.arrowtriangle.forward") {
                            DulcetQueueInsertionMenuItems.addToQueue(addition, in: store)
                        }
                    }
                }
            }
            Section {
                library
                downloads
                DulcetMacSongsPlaylistMenuItem(songs: songs.map(\.id))
            }
            Section { favorites }
        }
        .dulcetMenuGlyphs()
    }

    private var addition: DulcetQueueAddition {
        DulcetQueueAddition(tracks: songs.playableNow, sourceKind: sourceKind, sourceID: sourceID, sourceDisplayName: sourceName)
    }

    /// Adds those that aren't in My Library yet, or takes them out when all are.
    @ViewBuilder private var library: some View {
        if let session = store.librarySession, store.libraryIsPicked {
            let isMissing = { (song: DulcetReaderItem) in
                song.favouriteTarget.map { session.myLibraryMembership($0, albumRawID: song.albumID?.rawID) != .added } ?? false
            }
            if songs.contains(where: isMissing) {
                Button(DulcetStrings.addToLibrary, systemImage: "plus.circle") {
                    for song in songs.filter(isMissing) {
                        if let target = song.favouriteTarget { session.setMyLibraryMembership(target, added: true, albumRawID: song.albumID?.rawID) }
                    }
                }
            } else if session.canRemoveFromMyLibrary(songs) {
                Button(DulcetStrings.removeFromLibrary, systemImage: "minus.circle") { session.removeFromMyLibrary(songs) }
            }
        }
    }

    /// Download what isn't here and isn't on its way, or remove what is.
    @ViewBuilder private var downloads: some View {
        if songs.contains(where: { $0.playability != .downloaded && wanted($0) != nil }) {
            Button(DulcetStrings.download, systemImage: "arrow.down.circle") {
                songs.compactMap(wanted).forEach { store.downloadAction(for: $0)?() }
            }
        }
        if store.downloadsEnabled, songs.contains(where: { $0.playability == .downloaded }) {
            Button(DulcetStrings.removeDownload, systemImage: "minus.circle", role: .destructive) {
                songs.compactMap(\.playableTrack).filter { [.downloaded, .stale].contains(store.downloadState(for: $0)) }
                    .forEach { store.downloadAction(for: $0)?() }
            }
        }
    }

    private func wanted(_ song: DulcetReaderItem) -> DulcetTrack? {
        guard let track = song.playableTrack, ![.downloaded, .stale, .queued, .downloading].contains(store.downloadState(for: track)),
              store.downloadAction(for: track) != nil else { return nil }
        return track
    }

    @ViewBuilder private var favorites: some View {
        if let session = store.librarySession {
            let all = songs.allSatisfy { session.isFavourite($0.id, published: $0.isFavourite) }
            Button(all ? DulcetStrings.unfavorite : DulcetStrings.favorite, systemImage: all ? "heart.slash" : "heart") {
                for song in songs where session.isFavourite(song.id, published: song.isFavourite) == all {
                    if let target = song.favouriteTarget { session.setFavourite(target, favourite: !all) }
                }
            }
        }
    }
}

final class DulcetMacSongNSTableView: NSTableView {
    fileprivate var onReturn: () -> Void = {}
    fileprivate var onShown: () -> Void = {}
    /// The letters typed so far. AppKit's own type-to-select forgets them at a song that is not read yet.
    var onName: (String) -> Void = { _ in }
    fileprivate var canDelete: () -> Bool = { false }
    fileprivate var onDelete: () -> Void = {}
    fileprivate var menuForRow: (Int, NSEvent) -> NSMenu? = { _, _ in nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        // Not inside the update that brings the page back.
        if window != nil { DispatchQueue.main.async { [weak self] in self?.onShown() } }
    }

    override func mouseDown(with event: NSEvent) {
        super.mouseDown(with: event)
        onShown()
    }

    /// Edit > Delete.
    @objc func delete(_ sender: Any?) { onDelete() }

    override func validateUserInterfaceItem(_ item: any NSValidatedUserInterfaceItem) -> Bool {
        item.action == #selector(delete(_:)) ? canDelete() : super.validateUserInterfaceItem(item)
    }

    override func keyDown(with event: NSEvent) {
        if event.specialKey == .delete || event.specialKey == .deleteForward,
           event.modifierFlags.isDisjoint(with: [.command, .option, .control, .shift]), canDelete() { return onDelete() }
        let isReturn = ["\r", "\u{3}"].contains(event.charactersIgnoringModifiers)
        guard isReturn, event.modifierFlags.isDisjoint(with: [.command, .option, .control, .shift]) else {
            return super.keyDown(with: event)
        }
        onReturn()
    }

    override func menu(for event: NSEvent) -> NSMenu? {
        let row = row(at: convert(event.locationInWindow, from: nil))
        return row < 0 ? nil : menuForRow(row, event)
    }
}

/// A selected row takes the app's accent while the keyboard is in the table, as in every other list.
private final class DulcetMacSongRowView: NSTableRowView {
    override func drawSelection(in dirtyRect: NSRect) {
        (isEmphasized ? DulcetContrastColor.accent : .unemphasizedSelectedContentBackgroundColor).setFill()
        dirtyRect.intersection(bounds).fill()
    }
}

/// One column of a song: its words, and beside a title what is playing and what is on this Mac.
private final class DulcetMacSongCell: NSTableCellView {
    enum Playing { case playing, paused }

    private let label = NSTextField(labelWithString: String())
    /// Made when a row first needs one: most cells never do, and a page of rows has more than a hundred.
    private var playing: NSImageView?
    private var download: NSImageView?
    private var library: NSButton?
    private var onLibrary: () -> Void = {}
    private var isAdded = false
    private var isAvailable = true
    /// Every cell's text has the one height its font has.
    private static var heights: [NSFont: CGFloat] = [:]
    private static var symbols: [String: NSImage] = [:]

    init() {
        super.init(frame: .zero)
        label.lineBreakMode = .byTruncatingTail
        label.cell?.truncatesLastVisibleLine = true
        label.allowsExpansionToolTips = true
        textField = label
        addSubview(label)
        color()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("built in code") }

    func show(_ text: String, isNumber: Bool, fontSize: CGFloat, isAvailable: Bool) {
        label.stringValue = text
        label.alignment = isNumber ? .right : .left
        let font = isNumber ? NSFont.monospacedDigitSystemFont(ofSize: fontSize, weight: .regular) : NSFont.systemFont(ofSize: fontSize)
        if label.font != font { label.font = font }
        self.isAvailable = isAvailable
        color()
        needsLayout = true
    }

    func showMarks(playing state: Playing?, download downloadState: DulcetDownloadState) {
        let symbol = state.map { $0 == .playing ? "speaker.wave.2.fill" : "speaker.fill" }
        playing = mark(playing, symbol, says: DulcetStrings.nowPlaying)
        // A download on its way keeps the waiting mark: a table of spinning rows is hard to read.
        let kept = DulcetDownloadIndicator(downloadState).flatMap { $0.systemImage ?? DulcetDownloadIndicator.waiting.systemImage }
        download = mark(download, kept, says: downloadState == .downloaded ? DulcetStrings.downloaded : DulcetStrings.download)
        color()
        needsLayout = true
    }

    /// + or a check at the title's end, always there in a list of the server's.
    func showLibrary(isAdded: Bool?, of title: String, press: @escaping () -> Void) {
        guard let isAdded else {
            library?.isHidden = true
            return
        }
        let button = library ?? {
            let button = NSButton(title: String(), target: self, action: #selector(pressedLibrary))
            button.isBordered = false
            button.imagePosition = .imageOnly
            button.setAccessibilityIdentifier("dulcet.membership.quick")
            addSubview(button)
            library = button
            return button
        }()
        self.isAdded = isAdded
        onLibrary = press
        let says = isAdded ? DulcetStrings.removeFromLibrary : DulcetStrings.addToLibrary
        let symbol = isAdded ? "checkmark" : "plus"
        let image = Self.symbols[symbol] ?? NSImage(systemSymbolName: symbol, accessibilityDescription: nil)
        Self.symbols[symbol] = image
        button.image = image
        button.toolTip = says
        button.setAccessibilityLabel(DulcetStrings.readerRowAccessibility(says, title))
        button.isHidden = false
        color()
        needsLayout = true
    }

    @objc private func pressedLibrary() { onLibrary() }

    private func mark(_ view: NSImageView?, _ symbol: String?, says: String) -> NSImageView? {
        guard let symbol else {
            view?.isHidden = true
            return view
        }
        let key = symbol + says
        let image = Self.symbols[key] ?? NSImage(systemSymbolName: symbol, accessibilityDescription: says)
        Self.symbols[key] = image
        let shown = view ?? NSImageView()
        if view == nil { addSubview(shown) }
        shown.image = image
        shown.isHidden = false
        return shown
    }

    override var backgroundStyle: NSView.BackgroundStyle {
        didSet { color() }
    }

    /// On the accent everything takes the window's colour, light on dark blue and dark on light blue.
    private func color() {
        let isLit = backgroundStyle == .emphasized
        let secondary = DulcetContrastColor.secondaryText
        label.textColor = isLit ? .windowBackgroundColor : isAvailable ? .labelColor : secondary
        playing?.contentTintColor = isLit ? .windowBackgroundColor : DulcetContrastColor.accent
        download?.contentTintColor = isLit ? .windowBackgroundColor : secondary
        library?.contentTintColor = isLit ? .windowBackgroundColor : isAdded ? DulcetContrastColor.accent : secondary
        // Left to the selected row, AppKit draws a symbol white whatever its tint.
        for symbol in [playing, download, library] as [NSControl?] { symbol?.cell?.backgroundStyle = .normal }
    }

    override func layout() {
        super.layout()
        var words = bounds
        let side = DulcetMetrics.songRowStatusGlyphSize + DulcetSpacing.xxs
        if let playing, !playing.isHidden {
            playing.frame = NSRect(x: words.minX, y: (bounds.height - side) / 2, width: side, height: side)
            words = NSRect(x: words.minX + side + DulcetSpacing.xxs, y: 0, width: words.width - side - DulcetSpacing.xxs, height: words.height)
        }
        if let library, !library.isHidden {
            let width = DulcetMetrics.macRowMoreButtonSize
            library.frame = NSRect(x: words.maxX - width, y: 0, width: width, height: bounds.height)
            words.size.width -= width + DulcetSpacing.xxs
        }
        if let download, !download.isHidden {
            download.frame = NSRect(x: words.maxX - side, y: (bounds.height - side) / 2, width: side, height: side)
            words.size.width -= side + DulcetSpacing.xxs
        }
        let height = label.font.flatMap { Self.heights[$0] } ?? label.fittingSize.height
        if let font = label.font { Self.heights[font] = height }
        label.frame = NSRect(x: words.minX, y: ((bounds.height - height) / 2).rounded(), width: max(0, words.width), height: height)
    }
}
#endif
