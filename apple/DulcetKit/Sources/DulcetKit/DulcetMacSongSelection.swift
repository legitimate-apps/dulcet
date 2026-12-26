#if os(macOS)
import AppKit
import Observation
import SwiftUI

/// The songs of a list of rows in their order, so that Shift and Command can choose several of them.
@MainActor
final class DulcetMacSongList {
    typealias Row = DulcetMacSongSelection.Row

    private(set) var songs: [(row: Row, item: DulcetReaderItem)] = []
    fileprivate var play: (DulcetTrack) -> Void = { _ in }
    fileprivate var playSeveral: ([DulcetReaderItem]) -> Void = { _ in }
    fileprivate var menuForSeveral: ([DulcetReaderItem]) -> AnyView = { _ in AnyView(EmptyView()) }

    /// `songs` as the rows show them: each with the number its row is given.
    func show(_ songs: [(index: Int, item: DulcetReaderItem)], in store: DulcetPresentationStore, sourceName: String,
              sourceKind: DulcetPlaybackQueueSourceKind, sourceID: DulcetProviderItemID?, play: @escaping (DulcetTrack) -> Void) {
        self.songs = songs.filter { $0.item.playableTrack != nil }.map { (Row(song: $0.item.id, index: $0.index), $0.item) }
        self.play = play
        playSeveral = { [weak store] in
            store?.play(selected: $0, sourceName: sourceName, sourceKind: sourceKind, sourceID: sourceID)
        }
        menuForSeveral = {
            AnyView(DulcetMacSongsMenu(songs: $0, sourceName: sourceName, sourceKind: sourceKind, sourceID: sourceID))
        }
    }

    func clear(in store: DulcetPresentationStore) {
        songs = []
        store.songSelection.reconcile(in: self)
    }

    fileprivate func place(of row: Row?) -> Int? { songs.firstIndex { $0.row == row } }
}

extension EnvironmentValues {
    @Entry var dulcetMacSongList: DulcetMacSongList?
}

/// The songs selected in a Mac list, as in Music: one click selects a row, Shift and Command select more
/// where the page knows its list; a double click or Return plays
/// it. The selection stays when another control takes the keyboard, and goes with the page.
@MainActor
@Observable
final class DulcetMacSongSelection {
    /// A row, not a song: a playlist can hold one song twice.
    struct Row: Hashable {
        let song: DulcetProviderItemID
        let index: Int
    }

    private(set) var selected: Row?
    /// The rows chosen with it by Shift or Command.
    private(set) var others: Set<Row> = []
    /// The row the keyboard is in.
    fileprivate(set) var keyboardRow: Row?
    /// Where Shift last took the selection to.
    @ObservationIgnored private var lead: Row?
    @ObservationIgnored private var list: DulcetMacSongList?
    /// The song Go to Current Song asked for. The first row that shows it takes the selection.
    private(set) var rowToReveal: DulcetMacPlaylistRow.ID?
    var songToReveal: DulcetProviderItemID? { rowToReveal?.song }
    /// Whether the Songs table is on screen and has read this song.
    @ObservationIgnored var tableHolds: ((DulcetProviderItemID) -> Bool)?
    @ObservationIgnored private var play: (() -> Void)?
    @ObservationIgnored private var uncovered: (() -> Void)?
    /// What the selected songs' own context menu holds, for the menu bar's Song menu.
    private(set) var menu: (() -> AnyView)?
    /// Where Share Song in the menu bar opens its window.
    @ObservationIgnored var shareHost: Namespace.ID?
    /// What is chosen in the queue the keyboard is in. The Song menu is about that, not about the page's selection.
    struct InQueue {
        let list: UUID
        let rows: [DulcetQueueEntryID]
        let song: DulcetProviderItemID
        let menu: () -> AnyView
    }
    private(set) var inQueue: InQueue?

    func choose(inQueue chosen: InQueue) { inQueue = chosen }

    /// Another window's queue may have taken over by now.
    func leaveQueue(_ list: UUID) { if inQueue?.list == list { inQueue = nil } }
    @ObservationIgnored private let anchors = NSHashTable<DulcetMacSongRowAnchorView>.weakObjects()

    func select(_ row: Row, in list: DulcetMacSongList? = nil, menu: @escaping () -> AnyView, play: @escaping () -> Void) {
        self.play = play
        self.menu = menu
        self.list = list
        lead = row
        if !others.isEmpty { others = [] }
        if rowToReveal != nil { rowToReveal = nil }
        if selected != row { selected = row }
    }

    /// The player covers the page: the menu bar is about its song, and this selection is back when it closes.
    func cover() {
        let (selected, others, lead, list, play, menu) = (selected, others, lead, list, play, menu)
        clear()
        guard let selected else { return }
        uncovered = { [weak self] in
            guard let self else { return }
            (self.lead, self.list, self.play, self.menu, self.others, self.selected) = (lead, list, play, menu, others, selected)
        }
    }

    func uncover() {
        let back = uncovered
        uncovered = nil
        back?()
        if let list { reconcile(in: list) }
    }

    func clear() {
        uncovered = nil
        play = nil
        list = nil
        lead = nil
        if !others.isEmpty { others = [] }
        if menu != nil { menu = nil }
        if rowToReveal != nil { rowToReveal = nil }
        if selected != nil { selected = nil }
    }

    /// Play with nothing loaded starts the selected song.
    var canPlaySelected: Bool { selected != nil }

    func playSelected() { play?() }

    /// Return in `row`. The keyboard stays in a row that Command has just taken out of the selection.
    fileprivate func playSelected(from row: Row, orElse playRow: () -> Void) {
        if selected == nil || selected == row && others.isEmpty { playRow() } else { playSelected() }
    }

    func reveal(_ playing: DulcetNowPlaying) {
        let song = playing.current.id
        let index = playing.currentEntryIndex ?? playing.currentIndex
        var copy = playing.source?.playlistCopy ?? 0
        if playing.source?.kind == .playlist, playing.source?.playlistCopy == nil, !playing.shuffleEnabled,
           playing.queue.indices.contains(index), playing.queue[index].id == song {
            copy = playing.queue.prefix(index).count { $0.id == song }
        }
        rowToReveal = .init(song: song, copy: copy)
    }

    // MARK: Several songs

    func holds(_ row: Row) -> Bool { selected == row || others.contains(row) }

    /// Every song chosen, in the list's order, when `row` is one of several.
    func several(with row: Row) -> [DulcetReaderItem]? { !others.isEmpty && holds(row) ? several : nil }

    private var several: [DulcetReaderItem] { list?.songs.filter { holds($0.row) }.map(\.item) ?? [] }

    /// What Command does with a row: in, or out again. False when the selection is not in this list.
    fileprivate func toggle(_ row: Row, in list: DulcetMacSongList) -> Bool {
        guard let selected, list.place(of: selected) != nil, let place = list.place(of: row) else { return false }
        if !holds(row) {
            choose(row, with: others.union([selected]), in: list)
        } else if others.isEmpty {
            clear()
        } else if row != selected {
            choose(selected, with: others.subtracting([row]), in: list)
        } else if let next = list.songs.enumerated().filter({ others.contains($0.element.row) })
            .min(by: { abs($0.offset - place) < abs($1.offset - place) })?.element.row {
            choose(next, with: others.subtracting([next]), in: list)
        }
        return true
    }

    /// What Shift does with a row: every song from the one selected to it.
    fileprivate func extend(to row: Row, in list: DulcetMacSongList) -> Bool {
        guard let selected, let from = list.place(of: selected), let to = list.place(of: row) else { return false }
        choose(selected, with: Set(list.songs[min(from, to)...max(from, to)].map(\.row)).subtracting([selected]), in: list)
        lead = row
        return true
    }

    /// Shift and an arrow key: one song more, or one fewer.
    fileprivate func extend(down: Bool, in list: DulcetMacSongList) {
        guard let place = list.place(of: lead), list.songs.indices.contains(place + (down ? 1 : -1)) else { return }
        let row = list.songs[place + (down ? 1 : -1)].row
        guard extend(to: row, in: list) else { return }
        anchors.allObjects.first { $0.row == row && $0.window != nil }?.showWithNeighbours()
    }

    private func choose(_ row: Row, with others: Set<Row>, in list: DulcetMacSongList) {
        self.list = list
        self.others = others
        lead = row
        selected = row
        if others.isEmpty, let item = list.songs.first(where: { $0.row == row })?.item, let track = item.playableTrack {
            play = { [weak list] in if !item.isUnavailableOffline { list?.play(track) } }
            menu = { [weak list] in AnyView(DulcetMacSongMenu(song: item, onPlay: { list?.play(track) })) }
        } else {
            play = { [weak self, weak list] in
                guard let songs = self?.several, !songs.isEmpty else { return }
                list?.playSeveral(songs)
            }
            menu = { [weak self, weak list] in list?.menuForSeveral(self?.several ?? []) ?? AnyView(EmptyView()) }
        }
    }

    /// The menu of a song that is one of several chosen in `list`.
    func menuForSeveral(with song: DulcetProviderItemID, in list: DulcetMacSongList?) -> AnyView? {
        // `others` first: the row that asks is told when it changes, which `list` can't do.
        guard !others.isEmpty, let list, list === self.list, several.contains(where: { $0.id == song }) else { return nil }
        return list.menuForSeveral(several)
    }

    /// Album rows have new numbers after a refresh. Keep the range anchor and the end Shift moved.
    func reconcile(in list: DulcetMacSongList) {
        guard self.list === list, let selected else { return }
        let ids = Set(others.map(\.song) + [selected.song])
        let kept = list.songs.map(\.row).filter { ids.contains($0.song) }
        guard let anchor = kept.first(where: { $0.song == selected.song }) ?? kept.first else { return clear() }
        let end = kept.first { $0.song == lead?.song }
        if let keyboardRow { self.keyboardRow = list.songs.first { $0.row.song == keyboardRow.song }?.row }
        choose(anchor, with: Set(kept).subtracting([anchor]), in: list)
        lead = end ?? anchor
    }

    // MARK: Moving with the arrow keys

    fileprivate func register(_ anchor: DulcetMacSongRowAnchorView) { anchors.add(anchor) }

    /// Selects the row under or over `row`, and scrolls it into view.
    func move(from focused: Row, down: Bool) {
        let row = selected == nil ? focused : lead ?? focused
        guard let start = anchors.allObjects.first(where: { $0.row == row && $0.window != nil }) else { return }
        if let next = neighbour(of: start, down: down) {
            next.choose()
        } else {
            // A lazy list builds only the rows it shows: make the next one, then look again.
            start.showWithNeighbours()
            Task { @MainActor [weak self, weak start] in
                try? await Task.sleep(for: .milliseconds(30))
                guard let self, let start, self.holds(row) else { return }
                self.neighbour(of: start, down: down)?.choose()
            }
        }
    }

    private func neighbour(of start: DulcetMacSongRowAnchorView, down: Bool) -> DulcetMacSongRowAnchorView? {
        let from = start.frameInWindow
        return anchors.allObjects.filter { other in
            guard other !== start, other.window === start.window,
                  other.enclosingScrollView === start.enclosingScrollView else { return false }
            let frame = other.frameInWindow
            // Window coordinates grow upwards. Songs laid out in columns keep to their own column.
            guard frame.minX < from.maxX, frame.maxX > from.minX else { return false }
            return down ? frame.midY < from.midY : frame.midY > from.midY
        }
        .min { abs($0.frameInWindow.midY - from.midY) < abs($1.frameInWindow.midY - from.midY) }
    }
}

/// Marks where a song row is, for the arrow keys. It draws nothing and takes no clicks.
final class DulcetMacSongRowAnchorView: NSView {
    fileprivate var row: DulcetMacSongSelection.Row?
    fileprivate var onChoose: () -> Void = {}

    fileprivate var frameInWindow: NSRect { convert(bounds, to: nil) }

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    fileprivate func choose() {
        onChoose()
        showWithNeighbours()
    }

    /// One row more each way, so the next press finds a row the list has already built.
    fileprivate func showWithNeighbours() {
        scrollToVisible(bounds.insetBy(dx: 0, dy: -bounds.height))
    }
}

private struct DulcetMacSongRowAnchor: NSViewRepresentable {
    let row: DulcetMacSongSelection.Row
    let selection: DulcetMacSongSelection
    let onChoose: () -> Void

    func makeNSView(context: Context) -> DulcetMacSongRowAnchorView { DulcetMacSongRowAnchorView() }

    func updateNSView(_ view: DulcetMacSongRowAnchorView, context: Context) {
        view.row = row
        view.onChoose = onChoose
        selection.register(view)
    }
}

extension View {
    /// A song row's clicks and keys on the Mac: a click selects, a double click or Return plays once, the
    /// arrow keys move. Space is left to the Playback menu, where it is always play and pause.
    func dulcetMacSongRow(
        _ row: DulcetMacSongSelection.Row,
        in selection: DulcetMacSongSelection,
        track: DulcetTrack,
        focus: FocusState<Bool>.Binding,
        menu: @escaping () -> AnyView,
        play: @escaping () -> Void
    ) -> some View {
        modifier(DulcetMacSongRowInteraction(row: row, selection: selection, track: track, focus: focus, menu: menu, play: play))
    }
}

private struct DulcetMacSongRowInteraction: ViewModifier {
    let row: DulcetMacSongSelection.Row
    let selection: DulcetMacSongSelection
    let track: DulcetTrack
    let focus: FocusState<Bool>.Binding
    let menu: () -> AnyView
    let play: () -> Void
    @Environment(\.dulcetKeptPage) private var kept
    @Environment(\.dulcetMacSongList) private var list

    func body(content: Content) -> some View {
        content
            .contentShape(Rectangle())
            // Side by side: the first click of a double click selects at once, with no wait for a second.
            .gesture(TapGesture().onEnded { clicked() })
            .simultaneousGesture(TapGesture(count: 2).onEnded { play() })
            .focusable()
            .focused(focus)
            // The selection's own fill shows where the keyboard is.
            .focusEffectDisabled()
            .onChange(of: focus.wrappedValue) { _, focused in
                if focused {
                    selection.keyboardRow = row
                    // The keyboard comes with the mouse button's press, before the click says what Shift or Command do.
                    if !selection.holds(row), clickKeys.isEmpty { selection.select(row, in: list, menu: menu, play: play) }
                } else if selection.keyboardRow == row {
                    selection.keyboardRow = nil
                }
            }
            // Downloaded or changed since the click: the menu bar offers what the row's own menu does now.
            .onChange(of: track) { _, _ in if selection.selected == row, selection.others.isEmpty { selection.select(row, in: list, menu: menu, play: play) } }
            .onKeyPress(.return, phases: .down) { _ in
                selection.playSelected(from: row, orElse: play)
                return .handled
            }
            .onKeyPress(keys: [.upArrow, .downArrow]) { press in
                guard press.modifiers.isDisjoint(with: [.command, .option, .control]) else { return .ignored }
                if press.modifiers.contains(.shift) {
                    guard let list else { return .ignored }
                    selection.extend(down: press.key == .downArrow, in: list)
                } else {
                    selection.move(from: row, down: press.key == .downArrow)
                }
                return .handled
            }
            .background { DulcetMacSongRowAnchor(row: row, selection: selection, onChoose: choose) }
            .onChange(of: selection.songToReveal, initial: true) { _, song in
                if kept?.isShown != false, song == row.song { choose() }
            }
    }

    /// Shift or Command, held in a click in a list that knows its songs.
    private var clickKeys: NSEvent.ModifierFlags {
        guard list != nil, let event = NSApp.currentEvent, [.leftMouseDown, .leftMouseUp].contains(event.type) else { return [] }
        return event.modifierFlags.intersection([.shift, .command])
    }

    private func clicked() {
        let keys = clickKeys
        guard let list, keys.contains(.command) && selection.toggle(row, in: list)
            || keys.contains(.shift) && selection.extend(to: row, in: list) else { return choose() }
        // A row just taken out must not come back with the keyboard.
        if selection.holds(row) { focus.wrappedValue = true }
    }

    private func choose() {
        selection.select(row, in: list, menu: menu, play: play)
        focus.wrappedValue = true
    }
}

/// Scrolls a page to the song Go to Current Song asked for; the row then selects itself.
struct DulcetMacSongReveal: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    let proxy: ScrollViewProxy
    /// The page's songs in order, where its rows are identified by position (a playlist).
    let songOrder: [DulcetProviderItemID]
    @Environment(\.dulcetKeptPage) private var kept

    func body(content: Content) -> some View {
        content.task(id: Request(song: store?.songSelection.songToReveal, rows: songOrder.count)) {
            guard kept?.isShown != false, let song = store?.songSelection.songToReveal else { return }
            // The page can still be building its rows when it is opened for this song.
            for _ in 0..<40 {
                guard !Task.isCancelled, store?.songSelection.songToReveal == song else { return }
                proxy.scrollTo(song, anchor: .center)
                if let position = songOrder.firstIndex(of: song) { proxy.scrollTo(position, anchor: .center) }
                try? await Task.sleep(for: .milliseconds(100))
            }
        }
    }

    private struct Request: Equatable {
        let song: DulcetProviderItemID?
        let rows: Int
    }
}
#endif
