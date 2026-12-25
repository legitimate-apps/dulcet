#if os(macOS)
import AppKit
import Observation
import SwiftUI

/// The song selected in a Mac list, as in Music: one click selects a row; a double click or Return plays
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
    /// The song Go to Current Song asked for. The first row that shows it takes the selection.
    private(set) var songToReveal: DulcetProviderItemID?
    /// Whether the Songs table is on screen and has read this song.
    @ObservationIgnored var tableHolds: ((DulcetProviderItemID) -> Bool)?
    @ObservationIgnored private var play: (() -> Void)?
    /// What the selected songs' own context menu holds, for the menu bar's Song menu.
    private(set) var menu: (() -> AnyView)?
    /// Where Share Song in the menu bar opens its window.
    @ObservationIgnored var shareHost: Namespace.ID?
    @ObservationIgnored private let anchors = NSHashTable<DulcetMacSongRowAnchorView>.weakObjects()

    func select(_ row: Row, menu: @escaping () -> AnyView, play: @escaping () -> Void) {
        self.play = play
        self.menu = menu
        if songToReveal != nil { songToReveal = nil }
        if selected != row { selected = row }
    }

    func clear() {
        play = nil
        if menu != nil { menu = nil }
        if songToReveal != nil { songToReveal = nil }
        if selected != nil { selected = nil }
    }

    /// Play with nothing loaded starts the selected song.
    var canPlaySelected: Bool { selected != nil }

    func playSelected() { play?() }

    func reveal(_ song: DulcetProviderItemID) { songToReveal = song }

    // MARK: Moving with the arrow keys

    fileprivate func register(_ anchor: DulcetMacSongRowAnchorView) { anchors.add(anchor) }

    /// Selects the row under or over `row`, and scrolls it into view.
    func move(from row: Row, down: Bool) {
        guard let start = anchors.allObjects.first(where: { $0.row == row && $0.window != nil }) else { return }
        if let next = neighbour(of: start, down: down) {
            next.choose()
        } else {
            // A lazy list builds only the rows it shows: make the next one, then look again.
            start.showWithNeighbours()
            Task { @MainActor [weak self, weak start] in
                try? await Task.sleep(for: .milliseconds(30))
                guard let self, let start, self.selected == row else { return }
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

    func body(content: Content) -> some View {
        content
            .contentShape(Rectangle())
            // Side by side: the first click of a double click selects at once, with no wait for a second.
            .gesture(TapGesture().onEnded { choose() })
            .simultaneousGesture(TapGesture(count: 2).onEnded { play() })
            .focusable()
            .focused(focus)
            // The selection's own fill shows where the keyboard is.
            .focusEffectDisabled()
            .onChange(of: focus.wrappedValue) { _, focused in
                if focused { selection.select(row, menu: menu, play: play) }
            }
            // Downloaded or changed since the click: the menu bar offers what the row's own menu does now.
            .onChange(of: track) { _, _ in if selection.selected == row { selection.select(row, menu: menu, play: play) } }
            .onKeyPress(.return, phases: .down) { _ in
                play()
                return .handled
            }
            .onKeyPress(keys: [.upArrow, .downArrow]) { press in
                guard press.modifiers.isDisjoint(with: [.command, .option, .control, .shift]) else { return .ignored }
                selection.move(from: row, down: press.key == .downArrow)
                return .handled
            }
            .background { DulcetMacSongRowAnchor(row: row, selection: selection, onChoose: choose) }
            .onChange(of: selection.songToReveal, initial: true) { _, song in
                if kept?.isShown != false, song == row.song { choose() }
            }
    }

    private func choose() {
        focus.wrappedValue = true
        selection.select(row, menu: menu, play: play)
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
