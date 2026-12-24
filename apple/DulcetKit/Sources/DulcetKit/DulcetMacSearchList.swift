#if os(macOS)
import AppKit
import SwiftUI

/// The best matches in a list under Search's field while words are typed, for the keyboard, as in Music:
/// the arrows choose, Return opens or plays, Escape puts the list away. It shows what the page found, in
/// the page's order, and asks the server for nothing itself.
struct DulcetMacSearchList: ViewModifier {
    let results: [DulcetSearchResult]
    let text: String
    let open: (DulcetSearchResult.ID) -> Void
    @State private var list = DulcetMacSearchListState()
    @State private var hovered: DulcetSearchResult.ID?

    func body(content: Content) -> some View {
        content
            .overlay(alignment: .topLeading) {
                if list.isOpen, !list.rows.isEmpty {
                    rows
                        .frame(width: list.place.width)
                        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { list.place.size.height = $0 }
                        .offset(x: list.place.minX, y: list.place.minY)
                }
            }
            .background { DulcetMacSearchListKeys(list: list) }
            .onChange(of: results, initial: true) { _, results in list.found = .init(rows: results, open: open) }
            .onChange(of: text) { _, text in list.typed(text) }
    }

    private var rows: some View {
        VStack(spacing: 0) {
            ForEach(list.rows, id: \.id) { result in
                let chosen = result.id == list.chosen
                Button { list.take(result.id) } label: { row(result, chosen: chosen) }
                    .buttonStyle(.plain)
                    .background(plate(chosen: chosen, hovered: result.id == hovered),
                                in: RoundedRectangle(cornerRadius: DulcetMetrics.macRowSelectionCornerRadius, style: .continuous))
                    .onHover { inside in
                        if inside { hovered = result.id } else if hovered == result.id { hovered = nil }
                    }
                    .accessibilityAddTraits(chosen ? .isSelected : [])
            }
        }
        .padding(DulcetSpacing.xxs)
        .background(.regularMaterial, in: shape)
        .overlay { shape.strokeBorder(.separator) }
        .shadow(color: .black.opacity(0.18), radius: 12, y: 4)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.search.list")
    }

    private var shape: RoundedRectangle {
        RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous)
    }

    private func plate(chosen: Bool, hovered: Bool) -> AnyShapeStyle {
        if chosen { return AnyShapeStyle(Color.dulcetAccent) }
        return hovered ? AnyShapeStyle(.quaternary) : AnyShapeStyle(.clear)
    }

    private func row(_ result: DulcetSearchResult, chosen: Bool) -> some View {
        HStack(spacing: DulcetSpacing.xs) {
            DulcetArtworkView(artwork: result.artwork, size: DulcetMetrics.rowArtworkSize,
                              role: result.kind == .artist ? .artist : .cover)
                .clipShape(result.kind == .artist
                    ? AnyShape(Circle())
                    : AnyShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: DulcetMetrics.rowArtworkSize),
                                                style: .continuous)))
            VStack(alignment: .leading, spacing: 0) {
                Text(result.displayTitle)
                    .font(DulcetSongRowMetrics.coverRowTitleFont)
                    .dulcetForeground(chosen ? .labelOnAccentFill : .primaryTextOnRegularMaterial)
                Text(DulcetStrings.searchResultSubtitle(kind: result.kind.displayTitle, detail: result.subtitle))
                    .font(DulcetSongRowMetrics.coverRowDetailFont)
                    .dulcetForeground(chosen ? .labelOnAccentFill : .secondaryTextOnRegularMaterial)
            }
            .lineLimit(1)
            Spacer(minLength: 0)
        }
        .padding(DulcetSpacing.xxs)
        .contentShape(Rectangle())
    }
}

@MainActor @Observable
final class DulcetMacSearchListState {
    /// What was found, with the page's way to open just these.
    struct Found {
        var rows: [DulcetSearchResult] = []
        var open: (DulcetSearchResult.ID) -> Void = { _ in }
    }

    var found = Found()
    private(set) var isOpen = false
    private(set) var chosen: DulcetSearchResult.ID?
    /// The rows as they were when one was chosen: what arrives later must not move them under the arrow keys.
    private var held: Found?
    /// Where the list stands in the page.
    var place = CGRect.zero
    /// How many rows the window has room for.
    var room = DulcetMacSearchMetrics.listRows
    @ObservationIgnored var fieldHasKeyboard: () -> Bool = { false }

    var rows: [DulcetSearchResult] { held?.rows ?? Array(found.rows.prefix(room)) }

    func typed(_ text: String) {
        chosen = nil
        held = nil
        // Words can also come from a search done before, which a click brought back.
        isOpen = !text.trimmingCharacters(in: .whitespaces).isEmpty && fieldHasKeyboard()
    }

    func close() {
        isOpen = false
        chosen = nil
        held = nil
    }

    func take(_ id: DulcetSearchResult.ID) {
        let open = (held ?? found).open
        close()
        open(id)
    }

    /// Whether the key was the list's.
    func pressed(_ key: UInt16) -> Bool {
        let rows = rows
        let place = rows.firstIndex { $0.id == chosen }
        switch key {
        case Self.down:
            guard !rows.isEmpty else { return false }
            isOpen = true
            choose(rows[min((place ?? -1) + 1, rows.count - 1)], of: rows)
        case Self.up:
            guard isOpen, let place else { return false }
            if place == 0 { chosen = nil; held = nil } else { choose(rows[place - 1], of: rows) }
        case Self.returnKey, Self.enter:
            guard isOpen, let chosen, place != nil else { close(); return false }
            take(chosen)
        case Self.escape:
            guard isOpen, !rows.isEmpty else { return false }
            close()
        case Self.tab:
            close()
            return false
        default:
            return false
        }
        return true
    }

    private func choose(_ result: DulcetSearchResult, of rows: [DulcetSearchResult]) {
        if held == nil { held = Found(rows: rows, open: found.open) }
        chosen = result.id
        // The keyboard stays in the field, so VoiceOver has to be told.
        AccessibilityNotification.Announcement(
            DulcetStrings.readerRowAccessibility(result.displayTitle, result.kind.displayTitle)).post()
    }

    private static let down: UInt16 = 125, up: UInt16 = 126, returnKey: UInt16 = 36, enter: UInt16 = 76
    private static let escape: UInt16 = 53, tab: UInt16 = 48
}

/// Hands the list the keys pressed in Search's field, and says where that field stands.
private struct DulcetMacSearchListKeys: NSViewRepresentable {
    let list: DulcetMacSearchListState

    func makeNSView(context: Context) -> DulcetMacSearchListKeysView {
        let view = DulcetMacSearchListKeysView()
        view.list = list
        list.fieldHasKeyboard = { [weak view] in view?.fieldHasKeyboard() ?? false }
        return view
    }

    func updateNSView(_ view: DulcetMacSearchListKeysView, context: Context) {}
    static func dismantleNSView(_ view: DulcetMacSearchListKeysView, coordinator: ()) { view.stop() }
}

private final class DulcetMacSearchListKeysView: NSView {
    weak var list: DulcetMacSearchListState?
    private var monitor: Any?

    override var isFlipped: Bool { true }
    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        stop()
        guard window != nil else { list?.close(); return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .leftMouseDown, .rightMouseDown]) { [weak self] event in
            guard let self else { return event }
            return self.takes(event) ? nil : event
        }
    }

    func stop() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
    }

    override func setFrameSize(_ size: NSSize) {
        super.setFrameSize(size)
        // Not while SwiftUI is still laying the page out.
        DispatchQueue.main.async { [weak self] in self?.measure() }
    }

    /// Search's field while words can be typed in it.
    private var typing: NSSearchField? {
        guard let window, let editor = window.firstResponder as? NSText else { return nil }
        return window.toolbar?.items.lazy.compactMap(\.dulcetSearchField).first {
            $0.window === window && $0.placeholderString == DulcetStrings.searchPrompt && $0.currentEditor() === editor
        }
    }

    func fieldHasKeyboard() -> Bool {
        measure()
        return typing != nil
    }

    private func measure() {
        guard let list, let field = typing else { return }
        let frame = convert(field.bounds, from: field)
        let width = min(max(frame.width, DulcetMacSearchMetrics.listMinWidth), DulcetMacSearchMetrics.listMaxWidth)
        let y = max(0, frame.maxY) + DulcetSpacing.xxs
        let row = DulcetMetrics.rowArtworkSize + 2 * DulcetSpacing.xxs
        let room = Int((bounds.height - y - DulcetMacSearchMetrics.listBottomRoom) / row)
        let place = CGRect(x: frame.minX, y: y, width: width, height: list.place.height)
        if list.place != place { list.place = place }
        let rows = min(max(room, 1), DulcetMacSearchMetrics.listRows)
        if list.room != rows { list.room = rows }
    }

    private func takes(_ event: NSEvent) -> Bool {
        guard let list, let window, event.windowNumber == window.windowNumber else { return false }
        guard event.type == .keyDown else {
            // A click anywhere else puts the list away, and still does what it was for.
            if list.isOpen, !list.place.contains(convert(event.locationInWindow, from: nil)) { list.close() }
            return false
        }
        guard let field = typing else { list.close(); return false }
        guard event.modifierFlags.isDisjoint(with: [.command, .control, .option, .shift]),
              // While an input method composes a word, the keys are its own.
              (field.currentEditor() as? NSTextView)?.hasMarkedText() != true else { return false }
        return list.pressed(event.keyCode)
    }
}
#endif
