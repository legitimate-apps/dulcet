#if os(macOS)
import SwiftUI

/// Leaves the fill of the chosen rows to the rows, so a list here looks like every other list of songs.
struct DulcetMacListKeepsOwnFill: NSViewRepresentable {
    func makeNSView(context: Context) -> Finder { Finder() }
    func updateNSView(_ view: Finder, context: Context) { view.find() }

    final class Finder: DulcetMacBesideListView {
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            find()
        }

        /// The list's table is built beside this view, in the same turn or the next.
        func find() {
            Task { [weak self] in
                for _ in 0..<20 {
                    guard let self, self.window != nil else { return }
                    if let table = self.tableBeside() {
                        if table.selectionHighlightStyle != .none { table.selectionHighlightStyle = .none }
                        return
                    }
                    try? await Task.sleep(for: .milliseconds(20))
                }
            }
        }
    }
}

/// Keeps the rows on screen where they are when others arrive or leave above them: a list holds its distance
/// from the top instead. Rows are `rowHeight` tall, after `leading` rows of any height.
struct DulcetMacListKeepsPlace<ID: Hashable>: NSViewRepresentable {
    let ids: [ID]
    let rowHeight: CGFloat
    var leading = 0
    /// What the person set, such as the words typed or the order: with another one the list is another list.
    let shows: String

    func makeNSView(context: Context) -> DulcetMacBesideListView { DulcetMacBesideListView() }
    func makeCoordinator() -> Coordinator { Coordinator() }

    func updateNSView(_ view: DulcetMacBesideListView, context: Context) {
        let last = context.coordinator
        defer { (last.ids, last.shows) = (ids, shows) }
        guard last.shows == shows, last.ids != ids, !last.ids.isEmpty,
              let table = view.tableBeside(), let clip = table.enclosingScrollView?.contentView else { return }
        let start = leading > 0 && table.numberOfRows > leading ? table.rect(ofRow: leading).minY : 0
        let top = clip.bounds.minY + clip.contentInsets.top - start
        guard let rows = Self.rowsArrivedAbove(top / rowHeight, from: last.ids, to: ids), rows != 0 else { return }
        let count = ids.count + leading, by = CGFloat(rows) * rowHeight
        if table.numberOfRows == count { return Self.scroll(table, by: by) }
        Task { @MainActor [weak table] in
            // The table takes the change in this turn or the next.
            for _ in 0..<10 where table?.numberOfRows != count { await Task.yield() }
            if let table { Self.scroll(table, by: by) }
        }
    }

    private static func scroll(_ table: NSTableView, by points: CGFloat) {
        guard let scroll = table.enclosingScrollView else { return }
        let bounds = scroll.contentView.bounds
        scroll.contentView.scroll(to: NSPoint(x: bounds.minX, y: bounds.minY + points))
        scroll.reflectScrolledClipView(scroll.contentView)
    }

    /// How many more rows stand above the first one on screen, `top` rows down. Nil at the start of the
    /// list, where new rows should show.
    static func rowsArrivedAbove(_ top: CGFloat, from old: [ID], to new: [ID]) -> Int? {
        guard top >= 0.5, Int(top) < old.count else { return nil }
        let first = Int(top)
        let places = Dictionary(new.enumerated().map { ($1, $0) }, uniquingKeysWith: { a, _ in a })
        for index in first..<old.count {
            if let now = places[old[index]] { return now - index }
        }
        return nil
    }

    final class Coordinator {
        var ids: [ID] = []
        var shows = ""
    }
}

/// A view behind a SwiftUI list that finds the table AppKit draws it with.
class DulcetMacBesideListView: NSView {
    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    func tableBeside() -> NSTableView? {
        let place = convert(bounds, to: nil)
        var parent = superview
        while let view = parent {
            if let table = Self.table(in: view, at: place) { return table }
            parent = view.superview
        }
        return nil
    }

    private static func table(in view: NSView, at place: NSRect) -> NSTableView? {
        if let table = view as? NSTableView {
            let frame = (table.enclosingScrollView ?? table).convert((table.enclosingScrollView ?? table).bounds, to: nil)
            return frame.intersects(place) ? table : nil
        }
        for child in view.subviews {
            if let table = table(in: child, at: place) { return table }
        }
        return nil
    }
}
#endif
