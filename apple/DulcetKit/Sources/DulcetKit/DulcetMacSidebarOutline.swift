#if os(macOS) || os(iOS)
import SwiftUI

/// One row of the Mac's or the iPad's sidebar, named by the page it opens.
enum DulcetMacSidebarRow: Hashable, Sendable {
    case destination(DulcetSidebarDestination)
    /// A page of Library: one of its sections, a playlist or a pinned item.
    case page(DulcetReaderRoute)
}

extension DulcetReaderRoute {
    /// Whether a sidebar can list this page in its own right.
    var isSidebarPage: Bool {
        switch self {
        case .myLibrarySection, .serverSection, .downloaded, .wishlist, .playlist, .playlistFolder, .section(.genres), .section(.favourites): true
        default: false
        }
    }
}

struct DulcetMacSidebarEntry: Hashable, Identifiable {
    struct ID: Hashable {
        /// A playlist can be pinned or on the server too, so a row alone does not name an entry.
        let section: DulcetMacSidebarSection.ID
        let row: DulcetMacSidebarRow
    }

    let id: ID
    let title: String
    let symbol: String
    let identifier: String
    /// A playlist or pinned item, drawn with its cover and offering its menu.
    var item: DulcetReaderItem?
    /// What stands under this row by name, folding apart from its section.
    var list: List?
    /// How many rows it stands under.
    var depth = 0

    struct List: Hashable {
        let id: DulcetMacSidebarSection.ID
        var entries: [DulcetMacSidebarEntry]
    }

    /// It and every row under it, in whatever is not `folded`.
    func listed(folded: Set<DulcetMacSidebarSection.ID>, keeping lit: ID? = nil) -> [DulcetMacSidebarEntry] {
        guard let list else { return [self] }
        let under = list.entries.flatMap { $0.listed(folded: folded, keeping: lit) }
        return [self] + (folded.contains(list.id) ? under.filter { $0.id == lit } : under)
    }
}

struct DulcetMacSidebarSection: Hashable, Identifiable {
    enum ID: Hashable {
        case places, library, server, pinned, playlists, serverPlaylists
        /// What is in one of the folders among the person's playlists.
        case folder(String)

        /// Whose library its rows belong to.
        var library: DulcetLibraryPlace { self == .server || self == .serverPlaylists ? .server : .myLibrary }

        var name: String {
            switch self {
            case .places: "places"
            case .library: "library"
            case .server: "server"
            case .pinned: "pinned"
            case .playlists: "playlists"
            case .serverPlaylists: "serverPlaylists"
            case let .folder(id): "playlistFolder." + id
            }
        }

        /// Any but a folder, by its name.
        init?(name: String) {
            guard let list = [Self.places, .library, .server, .pinned, .playlists, .serverPlaylists].first(where: { $0.name == name }) else { return nil }
            self = list
        }
    }

    let id: ID
    /// Nil for the places at the top, which have no heading and do not collapse.
    var title: String?
    var entries: [DulcetMacSidebarEntry]

    /// Whether rows of `id` stand in it: its own, or those of a list under one of its rows.
    func holds(_ id: ID) -> Bool { self.id == id || listedEntries.contains { $0.id.section == id } }

    /// Its rows with those that stand under one of them.
    var listedEntries: [DulcetMacSidebarEntry] { listedEntries(folded: []) }

    /// `lit` stays listed in a folded list: a tab view loses its page with the lit tab.
    func listedEntries(folded: Set<ID>, keeping lit: DulcetMacSidebarEntry.ID? = nil) -> [DulcetMacSidebarEntry] {
        entries.flatMap { $0.listed(folded: folded, keeping: lit) }
    }
}
#endif

#if os(macOS)
import AppKit

/// The Mac's sidebar as an AppKit outline, which is what Music's is: headings and a list of playlists
/// that fold, arrow keys, and rows built only as they scroll into view. The labels draw the arrows,
/// because the outline's own show only under the pointer.
///
/// It is not a SwiftUI `List` because a `List` with a selection in a split view's sidebar makes the
/// split view empty the detail column's navigation stack whenever the lit row changes, some
/// milliseconds after the chosen page went on it. OBSERVED on macOS 27.3 in a window of eighty
/// lines: 9 of 9 page changes with a `List`, 0 of 9 with an outline. ``DulcetReaderStackPresentation``
/// puts the page back once, but after a press on a menu item it did so before the stack had drawn
/// its empty root, and the window stayed on the wrong page.
struct DulcetMacSidebarOutline<Label: View>: NSViewRepresentable {
    let sections: [DulcetMacSidebarSection]
    let selection: DulcetMacSidebarRow?
    let collapsed: Set<DulcetMacSidebarSection.ID>
    let rowHeight: CGFloat
    let headingHeight: CGFloat
    /// Called when a row is chosen, and again when the lit row is clicked.
    /// Whether by a click: the arrow keys may only be passing over it.
    let onChoose: (DulcetMacSidebarRow, Bool) -> Void
    let onCollapse: (DulcetMacSidebarSection.ID, Bool) -> Void
    /// Songs or an album were dropped on a playlist the person can change.
    let onDrop: (DulcetPlaylistAddition, DulcetReaderItem) -> Void
    /// The person's folders, where playlists can be moved between them.
    let folders: DulcetPlaylistFolderTree?
    /// A playlist or a folder was dropped on a folder, or on the row over all playlists (nil).
    let onMove: (DulcetReaderItem, String?) -> Void
    /// Draws a heading (`entry` nil) or a row, lit when it is the selected one.
    @ViewBuilder let label: (DulcetMacSidebarSection, DulcetMacSidebarEntry?, Bool) -> Label

    func makeCoordinator() -> DulcetMacSidebarCoordinator { DulcetMacSidebarCoordinator() }

    func makeNSView(context: Context) -> NSScrollView {
        let outline = DulcetMacSidebarOutlineView()
        let column = NSTableColumn(identifier: NSUserInterfaceItemIdentifier("sidebar"))
        outline.addTableColumn(column)
        outline.outlineTableColumn = column
        outline.headerView = nil
        outline.style = .sourceList
        outline.backgroundColor = .clear
        outline.indentationPerLevel = 0
        outline.floatsGroupRows = false
        outline.setAccessibilityLabel(DulcetStrings.sidebar)
        outline.dataSource = context.coordinator
        outline.delegate = context.coordinator
        outline.target = context.coordinator
        outline.action = #selector(DulcetMacSidebarCoordinator.clicked(_:))
        outline.registerForDraggedTypes([DulcetMacPlaylistDrag.type, DulcetMacPlaylistDrag.placeType])
        let scroll = NSScrollView()
        scroll.documentView = outline
        scroll.drawsBackground = false
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        context.coordinator.outline = outline
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        let coordinator = context.coordinator
        coordinator.onChoose = onChoose
        coordinator.onCollapse = onCollapse
        coordinator.onDrop = onDrop
        coordinator.folders = folders
        coordinator.onMove = onMove
        // The whole environment would carry its "accessibility is off" of the first drawing into every
        // row, and VoiceOver would find the rows empty (OBSERVED on macOS 27.3).
        let textSize = context.environment.dynamicTypeSize
        coordinator.makeLabel = { section, entry, isLit in
            AnyView(label(section, entry, isLit).environment(\.dynamicTypeSize, textSize))
        }
        coordinator.show(sections, collapsed: collapsed, selection: selection,
                         rowHeight: rowHeight, headingHeight: headingHeight)
    }
}

/// The outline's items need one lasting object each, or it forgets which headings are open.
private final class DulcetMacSidebarNode: NSObject {
    let sectionID: DulcetMacSidebarSection.ID
    let entryID: DulcetMacSidebarEntry.ID?

    init(section: DulcetMacSidebarSection.ID, entry: DulcetMacSidebarEntry.ID? = nil) {
        sectionID = section
        entryID = entry
    }
}

@MainActor
final class DulcetMacSidebarCoordinator: NSObject, NSOutlineViewDataSource, NSOutlineViewDelegate {
    fileprivate weak var outline: DulcetMacSidebarOutlineView?
    fileprivate var onChoose: (DulcetMacSidebarRow, Bool) -> Void = { _, _ in }
    fileprivate var onCollapse: (DulcetMacSidebarSection.ID, Bool) -> Void = { _, _ in }
    fileprivate var onDrop: (DulcetPlaylistAddition, DulcetReaderItem) -> Void = { _, _ in }
    fileprivate var folders: DulcetPlaylistFolderTree?
    fileprivate var onMove: (DulcetReaderItem, String?) -> Void = { _, _ in }
    fileprivate var makeLabel: (DulcetMacSidebarSection, DulcetMacSidebarEntry?, Bool) -> AnyView = { _, _, _ in AnyView(EmptyView()) }

    private var sections: [DulcetMacSidebarSection] = []
    private var entries: [DulcetMacSidebarEntry.ID: DulcetMacSidebarEntry] = [:]
    private var headingNodes: [DulcetMacSidebarSection.ID: DulcetMacSidebarNode] = [:]
    private var entryNodes: [DulcetMacSidebarEntry.ID: DulcetMacSidebarNode] = [:]
    /// The outline asks for its rows one at a time, so they are laid out once for each new list.
    private var topNodes: [DulcetMacSidebarNode] = []
    private var sectionNodes: [DulcetMacSidebarSection.ID: [DulcetMacSidebarNode]] = [:]
    /// The rows under a row, by the list they are.
    private var listNodes: [DulcetMacSidebarSection.ID: [DulcetMacSidebarNode]] = [:]
    private var rowHeight: CGFloat = 0
    private var headingHeight: CGFloat = 0
    /// The outline is being changed to match the store, so what it reports is not the person's.
    private var isMatching = false
    /// The row that was lit when the mouse button went down: only a click on that one is a second click.
    private var litBeforeClick: DulcetMacSidebarEntry.ID?
    private var isClicking = false
    /// The outline has said which row the click under way chose.
    private var clickWasTaken = false
    /// A chosen row that is lit while its page has not been asked for yet.
    private var awaitedChoice: DispatchWorkItem?

    fileprivate func show(_ updated: [DulcetMacSidebarSection], collapsed: Set<DulcetMacSidebarSection.ID>,
                          selection: DulcetMacSidebarRow?, rowHeight: CGFloat, headingHeight: CGFloat) {
        guard let outline else { return }
        isMatching = true
        defer { isMatching = false }
        let resized = self.rowHeight != rowHeight || self.headingHeight != headingHeight
        self.rowHeight = rowHeight
        self.headingHeight = headingHeight
        let shape = { (sections: [DulcetMacSidebarSection]) in sections.map { ($0.id, $0.listedEntries.map(\.id)) } }
        // A row being pressed is lit, but not yet the store's: putting the store's back would lose the click.
        let pressed = isClicking || awaitedChoice != nil ? node(atRow: outline.selectedRow)?.entryID : nil
        let reshaped = !shape(sections).elementsEqual(shape(updated)) { $0.0 == $1.0 && $0.1 == $1.1 }
        sections = updated
        entries = Dictionary(updated.flatMap(\.listedEntries).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        if reshaped {
            entryNodes = entryNodes.filter { entries[$0.key] != nil }
            sectionNodes = Dictionary(uniqueKeysWithValues: updated.map { ($0.id, $0.entries.map { entryNode($0.id) }) })
            listNodes = Dictionary(updated.flatMap(\.listedEntries).compactMap { entry in
                entry.list.map { ($0.id, $0.entries.map { entryNode($0.id) }) }
            }, uniquingKeysWith: { first, _ in first })
            topNodes = updated.flatMap { $0.title == nil ? sectionNodes[$0.id] ?? [] : [headingNode($0.id)] }
            outline.reloadData()
        } else if resized {
            outline.noteHeightOfRows(withIndexesChanged: IndexSet(integersIn: 0..<outline.numberOfRows))
        }
        for section in updated where section.title != nil {
            match(headingNode(section.id), isOpen: !collapsed.contains(section.id), at: reshaped, in: outline)
            for entry in section.listedEntries {
                guard let list = entry.list else { continue }
                match(entryNode(entry.id), isOpen: !collapsed.contains(list.id), at: reshaped, in: outline)
            }
        }
        if let pressed, entries[pressed] != nil {
            if reshaped { light(outline.row(forItem: entryNode(pressed)), in: outline) }
        } else {
            select(selection, in: outline)
        }
        outline.enumerateAvailableRowViews { view, _ in
            (view.view(atColumn: 0) as? DulcetMacSidebarCell)?.redraw(isLit: view.isSelected)
        }
    }

    private func match(_ node: DulcetMacSidebarNode, isOpen: Bool, at once: Bool, in outline: NSOutlineView) {
        guard outline.isItemExpanded(node) != isOpen else { return }
        let folding = once || NSWorkspace.shared.accessibilityDisplayShouldReduceMotion ? outline : outline.animator()
        if isOpen { folding.expandItem(node) } else { folding.collapseItem(node) }
    }

    private func select(_ selection: DulcetMacSidebarRow?, in outline: NSOutlineView) {
        if let selected = node(atRow: outline.selectedRow)?.entryID, selected.row == selection { return }
        let rows = sections.lazy.flatMap(\.listedEntries).filter { $0.id.row == selection }
            .map { outline.row(forItem: self.entryNode($0.id)) }
        // Nothing is lit while the row is folded away, as in Music.
        light(rows.first { $0 >= 0 } ?? -1, in: outline)
    }

    private func light(_ row: Int, in outline: NSOutlineView) {
        guard row >= 0 else {
            outline.deselectAll(nil)
            return
        }
        guard outline.selectedRow != row else { return }
        outline.selectRowIndexes([row], byExtendingSelection: false)
        outline.scrollRowToVisible(row)
    }

    private func headingNode(_ id: DulcetMacSidebarSection.ID) -> DulcetMacSidebarNode {
        if let node = headingNodes[id] { return node }
        let node = DulcetMacSidebarNode(section: id)
        headingNodes[id] = node
        return node
    }

    private func entryNode(_ id: DulcetMacSidebarEntry.ID) -> DulcetMacSidebarNode {
        if let node = entryNodes[id] { return node }
        let node = DulcetMacSidebarNode(section: id.section, entry: id)
        entryNodes[id] = node
        return node
    }

    private func node(atRow row: Int) -> DulcetMacSidebarNode? {
        row >= 0 ? outline?.item(atRow: row) as? DulcetMacSidebarNode : nil
    }

    private func children(of item: Any?) -> [DulcetMacSidebarNode] {
        guard let node = item as? DulcetMacSidebarNode else { return topNodes }
        return list(of: node).flatMap { $0 == node.sectionID ? sectionNodes[$0] : listNodes[$0] } ?? []
    }

    /// What `item` folds: a heading its section, a row the list under it.
    private func list(of item: Any) -> DulcetMacSidebarSection.ID? {
        guard let node = item as? DulcetMacSidebarNode else { return nil }
        guard let entryID = node.entryID else { return node.sectionID }
        return entries[entryID]?.list?.id
    }

    private func isHeading(_ item: Any) -> Bool { (item as? DulcetMacSidebarNode)?.entryID == nil }

    // MARK: Contents

    func outlineView(_ outlineView: NSOutlineView, numberOfChildrenOfItem item: Any?) -> Int { children(of: item).count }
    func outlineView(_ outlineView: NSOutlineView, child index: Int, ofItem item: Any?) -> Any { children(of: item)[index] }
    func outlineView(_ outlineView: NSOutlineView, isItemExpandable item: Any) -> Bool { list(of: item) != nil }
    func outlineView(_ outlineView: NSOutlineView, isGroupItem item: Any) -> Bool { isHeading(item) }

    func outlineView(_ outlineView: NSOutlineView, heightOfRowByItem item: Any) -> CGFloat {
        isHeading(item) ? headingHeight : rowHeight
    }

    func outlineView(_ outlineView: NSOutlineView, rowViewForItem item: Any) -> NSTableRowView? {
        DulcetMacSidebarRowView()
    }

    func outlineView(_ outlineView: NSOutlineView, viewFor tableColumn: NSTableColumn?, item: Any) -> NSView? {
        guard let node = item as? DulcetMacSidebarNode else { return nil }
        return DulcetMacSidebarCell(isHeading: node.entryID == nil, controls: controls(of: node)) { [weak self] isLit in
            guard let self, let section = self.sections.first(where: { $0.holds(node.sectionID) }) else {
                return AnyView(EmptyView())
            }
            return self.makeLabel(section, node.entryID.flatMap { self.entries[$0] }, isLit)
        }
    }

    /// The buttons at the end of its row: an arrow, and a + where all of a library's playlists stand under it.
    private func controls(of node: DulcetMacSidebarNode) -> Int {
        guard let list = list(of: node) else { return 0 }
        if case .folder = list { return 1 }
        return 2
    }

    // MARK: Moving a playlist or a folder

    func outlineView(_ outlineView: NSOutlineView, pasteboardWriterForItem item: Any) -> (any NSPasteboardWriting)? {
        guard folders != nil, let id = (item as? DulcetMacSidebarNode)?.entryID, isInFolders(id.section), let moved = entries[id]?.item else { return nil }
        return DulcetMacPlaylistDrag.pasteboardItem(moving: moved)
    }

    private func isInFolders(_ section: DulcetMacSidebarSection.ID) -> Bool {
        if case .folder = section { true } else { section == .playlists }
    }

    /// The row that takes what is dropped here, with its folder: a folder, or for a playlist the row it stands under.
    private func place(at location: NSPoint, in outline: NSOutlineView) -> (node: DulcetMacSidebarNode, folder: String?)? {
        var node = node(atRow: outline.row(at: outline.convert(location, from: nil)))
        while let current = node {
            switch current.entryID.flatMap({ entries[$0]?.list?.id }) {
            case .playlists: return (current, nil)
            case let .folder(id): return (current, id)
            default: node = current.entryID.map { isInFolders($0.section) } == true ? outline.parent(forItem: current) as? DulcetMacSidebarNode : nil
            }
        }
        return nil
    }

    // MARK: Dropping on a playlist

    private func playlist(_ item: Any?) -> DulcetReaderItem? {
        guard let playlist = (item as? DulcetMacSidebarNode)?.entryID.flatMap({ entries[$0]?.item }),
              playlist.isEditable else { return nil }
        return playlist
    }

    /// Between two playlists the drop is the nearer one's, which the outline proposes as its parent's child.
    func outlineView(_ outlineView: NSOutlineView, validateDrop info: any NSDraggingInfo, proposedItem item: Any?,
                     proposedChildIndex index: Int) -> NSDragOperation {
        if DulcetMacPlaylistDrag.moved(on: info.draggingPasteboard) != nil {
            guard let place = place(at: info.draggingLocation, in: outlineView),
                  DulcetMacPlaylistDrag.canMove(into: place.folder, of: folders) != nil else { return [] }
            outlineView.setDropItem(place.node, dropChildIndex: NSOutlineViewDropOnItemIndex)
            return .move
        }
        guard DulcetMacPlaylistDrag.addition(on: info.draggingPasteboard) != nil else { return [] }
        let row = outlineView.row(at: outlineView.convert(info.draggingLocation, from: nil))
        guard let node = node(atRow: row), playlist(node) != nil else { return [] }
        outlineView.setDropItem(node, dropChildIndex: NSOutlineViewDropOnItemIndex)
        return .copy
    }

    func outlineView(_ outlineView: NSOutlineView, acceptDrop info: any NSDraggingInfo, item: Any?, childIndex index: Int) -> Bool {
        if DulcetMacPlaylistDrag.moved(on: info.draggingPasteboard) != nil {
            guard let place = place(at: info.draggingLocation, in: outlineView),
                  let moved = DulcetMacPlaylistDrag.canMove(into: place.folder, of: folders) else { return false }
            onMove(moved, place.folder)
            return true
        }
        guard let addition = DulcetMacPlaylistDrag.addition(on: info.draggingPasteboard), let playlist = playlist(item) else { return false }
        DulcetMacPlaylistDrag.begin(nil)
        onDrop(addition, playlist)
        return true
    }

    // MARK: Choosing

    /// A click on a heading or below the last row leaves the page where it is; the arrow keys pass over
    /// headings. With this method the outline asks for no row on its own.
    func outlineView(_ outlineView: NSOutlineView, selectionIndexesForProposedSelection proposed: IndexSet) -> IndexSet {
        let lit = outlineView.selectedRowIndexes
        guard var row = proposed.first, node(atRow: row)?.entryID == nil else { return proposed.isEmpty ? lit : proposed }
        guard !isClicking, let from = lit.first else { return lit }
        let step = row > from ? 1 : -1
        while (0..<outlineView.numberOfRows).contains(row), node(atRow: row)?.entryID == nil { row += step }
        return node(atRow: row)?.entryID == nil ? lit : [row]
    }

    /// Typing a name goes to its row.
    func outlineView(_ outlineView: NSOutlineView, typeSelectStringFor tableColumn: NSTableColumn?, item: Any) -> String? {
        (item as? DulcetMacSidebarNode)?.entryID.flatMap { entries[$0]?.title }
    }

    fileprivate func clickBegins(in outline: NSOutlineView) {
        litBeforeClick = node(atRow: outline.selectedRow)?.entryID
        isClicking = true
        clickWasTaken = false
    }

    fileprivate func clickEnded() {
        // When its rows were laid out anew under the press, the outline does not say what was chosen.
        if !clickWasTaken, let entry = outline.flatMap({ node(atRow: $0.selectedRow)?.entryID }), entry != litBeforeClick {
            choose(entry)
        }
        isClicking = false
    }

    func outlineViewSelectionDidChange(_ notification: Notification) {
        guard !isMatching, let outline, let entry = node(atRow: outline.selectedRow)?.entryID else { return }
        clickWasTaken = true
        choose(entry)
    }

    private func choose(_ entry: DulcetMacSidebarEntry.ID) {
        // The row lights up at the press. Its page, which can take long to build, begins once that is on
        // the screen; through a held arrow key only the row it stops on gets one.
        awaitedChoice?.cancel()
        let (row, byClick) = (entry.row, isClicking)
        let choice = DispatchWorkItem { [weak self] in
            self?.awaitedChoice = nil
            self?.onChoose(row, byClick)
        }
        awaitedChoice = choice
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(20), execute: choice)
    }

    /// The end of a click on any row. One on the row that was already lit returns it to its first page.
    @objc fileprivate func clicked(_ sender: NSOutlineView) {
        guard let entry = node(atRow: sender.clickedRow)?.entryID, entry == litBeforeClick else { return }
        awaitedChoice?.cancel()
        awaitedChoice = nil
        onChoose(entry.row, true)
    }

    func outlineViewItemDidExpand(_ notification: Notification) { report(notification, isCollapsed: false) }
    func outlineViewItemDidCollapse(_ notification: Notification) { report(notification, isCollapsed: true) }

    private func report(_ notification: Notification, isCollapsed: Bool) {
        guard !isMatching, let list = notification.userInfo?["NSObject"].flatMap({ list(of: $0) }) else { return }
        onCollapse(list, isCollapsed)
    }
}

final class DulcetMacSidebarOutlineView: NSOutlineView {
    /// The labels carry arrows of their own, which always show.
    override func frameOfOutlineCell(atRow row: Int) -> NSRect { .zero }

    override func mouseDown(with event: NSEvent) {
        (delegate as? DulcetMacSidebarCoordinator)?.clickBegins(in: self)
        // Returns once the button is up, and the row's action was sent.
        super.mouseDown(with: event)
        (delegate as? DulcetMacSidebarCoordinator)?.clickEnded()
    }

    /// A row's menu is the one its label carries, asked for from the label's middle so that a click
    /// beside the label opens it too.
    override func menu(for event: NSEvent) -> NSMenu? {
        let row = row(at: convert(event.locationInWindow, from: nil))
        guard row >= 0, let cell = view(atColumn: 0, row: row, makeIfNecessary: false) as? DulcetMacSidebarCell else { return nil }
        return cell.menu(like: event)
    }
}

/// The lit row's fill stays grey while the keyboard is in the sidebar, as Music's does.
private final class DulcetMacSidebarRowView: NSTableRowView {
    override var isEmphasized: Bool {
        get { false }
        set {}
    }

    override var isSelected: Bool {
        didSet {
            guard numberOfColumns > 0 else { return }
            (view(atColumn: 0) as? DulcetMacSidebarCell)?.redraw(isLit: isSelected)
        }
    }

    override func didAddSubview(_ subview: NSView) {
        super.didAddSubview(subview)
        (subview as? DulcetMacSidebarCell)?.redraw(isLit: isSelected)
    }
}

private final class DulcetMacSidebarCell: NSTableCellView {
    private let isHeading: Bool
    private let controls: Int
    private let label: (Bool) -> AnyView
    private let host: NSHostingView<AnyView>

    init(isHeading: Bool, controls: Int, label: @escaping (Bool) -> AnyView) {
        self.isHeading = isHeading
        self.controls = controls
        self.label = label
        host = NSHostingView(rootView: label(false))
        super.init(frame: .zero)
        host.sizingOptions = []
        host.autoresizingMask = [.width, .height]
        addSubview(host)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("Not used from a nib") }

    func redraw(isLit: Bool) { host.rootView = label(isLit) }

    /// Clicks on a row are the outline's, but for the buttons at the end of a row that folds. A heading
    /// is a button of its own.
    override func hitTest(_ point: NSPoint) -> NSView? {
        let buttons = bounds.maxX - CGFloat(controls) * DulcetMetrics.macSidebarControlWidth
        let isOnButtons = controls > 0 && convert(point, from: superview).x >= buttons
        return isHeading || isOnButtons ? super.hitTest(point) : nil
    }

    func menu(like event: NSEvent) -> NSMenu? {
        let middle = host.convert(NSPoint(x: host.bounds.midX, y: host.bounds.midY), to: nil)
        return NSEvent.mouseEvent(
            with: event.type, location: middle, modifierFlags: event.modifierFlags, timestamp: event.timestamp,
            windowNumber: event.windowNumber, context: nil, eventNumber: event.eventNumber,
            clickCount: event.clickCount, pressure: event.pressure
        ).flatMap(host.menu(for:))
    }
}
#endif
