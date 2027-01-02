#if os(macOS)
import AppKit
import SwiftUI

extension View {
    /// Letters typed anywhere but in a text field go to this list's own type-to-select, also while the
    /// sidebar has the keyboard: choosing Songs and typing a name finds the song.
    func dulcetMacTypingGoesToList() -> some View {
        background(DulcetMacTypedNames(onType: nil))
    }

    /// The same for a page that finds the name itself, as a grid does: the letters typed so far.
    func dulcetMacTyping(_ onType: @escaping (String) -> Void) -> some View {
        background(DulcetMacTypedNames(onType: onType))
    }
}

private struct DulcetMacTypedNames: NSViewRepresentable {
    let onType: ((String) -> Void)?

    func makeNSView(context: Context) -> DulcetMacTypedNamesView { DulcetMacTypedNamesView() }
    func updateNSView(_ view: DulcetMacTypedNamesView, context: Context) {
        view.onType = onType
        view.isOn = context.environment.isEnabled
    }
    static func dismantleNSView(_ view: DulcetMacTypedNamesView, coordinator: ()) { view.stop() }
}

final class DulcetMacTypedNamesView: NSView {
    var onType: ((String) -> Void)?
    /// Not while the player covers the page.
    var isOn = true
    private var monitor: Any?
    private var typed = ""
    private var lastKey: TimeInterval = 0

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        stop()
        guard window != nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard let self else { return event }
            return self.handle(event)
        }
    }

    func stop() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
    }

    /// The event for whoever has the keyboard, which can now be the list, or nil once it was taken here.
    func handle(_ event: NSEvent) -> NSEvent? {
        guard isOn, let window, event.windowNumber == window.windowNumber, window.attachedSheet == nil,
              !isHiddenOrHasHiddenAncestor, !(window.firstResponder is NSText),
              event.modifierFlags.isDisjoint(with: [.command, .control, .option]),
              let characters = event.charactersIgnoringModifiers, let first = characters.first,
              first.isLetter || first.isNumber || continuesName(first, at: event.timestamp) else { return event }
        let shown = list(in: window.contentView)
        if let shown, window.firstResponder !== shown { window.makeFirstResponder(shown) }
        guard let onType = onType ?? (shown as? DulcetMacSongNSTableView)?.onName else { return event }
        // As long a pause as AppKit's lists allow before a letter begins a new name.
        typed = event.timestamp - lastKey > 1 ? characters : typed + characters
        lastKey = event.timestamp
        onType(typed)
        return nil
    }

    /// A space inside a name being typed is part of it. Before one it is Play.
    private func continuesName(_ character: Character, at time: TimeInterval) -> Bool {
        character == " " && !typed.isEmpty && time - lastKey <= 1
    }

    /// The list drawn over this view.
    private func list(in view: NSView?) -> NSTableView? {
        guard let view, !view.isHidden else { return nil }
        if let table = view as? NSTableView {
            let middle = convert(NSPoint(x: bounds.midX, y: bounds.midY), to: nil)
            return table.enclosingScrollView.map { $0.convert($0.bounds, to: nil).contains(middle) } == true ? table : nil
        }
        for subview in view.subviews.reversed() {
            if let found = list(in: subview) { return found }
        }
        return nil
    }
}

/// Goes to the first album of the typed name in a grid of albums in title or artist order. A long list is
/// read a part at a time: the reader finds the letter in the part not read yet, and the name in that.
@MainActor
final class DulcetMacAlbumNames {
    private var awaited: String?

    func type(_ typed: String, in model: DulcetLibraryWindowModel) {
        guard let window = model.window else { return }
        awaited = nil
        if show(typed, in: model) { return }
        guard window.growsAtEnd || window.leadingOffset > 0, let letter = typed.first else { return }
        awaited = typed
        model.jumpToLetter(letter.isLetter ? String(letter).folding(options: .diacriticInsensitive, locale: nil).uppercased() : "#")
    }

    func windowChanged(in model: DulcetLibraryWindowModel) {
        guard let typed = awaited, model.window?.freshness != .loading else { return }
        if show(typed, in: model) { awaited = nil }
    }

    private func show(_ typed: String, in model: DulcetLibraryWindowModel) -> Bool {
        guard let found = Self.album(typed, in: model.window?.items ?? [], byArtist: model.query == .albums(.alphabeticalByArtist)) else { return false }
        model.scroll(to: found)
        return true
    }

    /// "The Discovery" stands under D, and is found by either word.
    static func album(_ typed: String, in items: [DulcetReaderItem], byArtist: Bool = false) -> DulcetProviderItemID? {
        let options: String.CompareOptions = [.anchored, .caseInsensitive, .diacriticInsensitive]
        let names = items.lazy.map { (id: $0.id, name: byArtist ? $0.artistName ?? "" : $0.displayTitle) }
        return names.first { $0.name.range(of: typed, options: options) != nil }?.id
            ?? names.first { name in
                guard let article = name.name.range(of: "^(the|an?) ", options: [.regularExpression, .caseInsensitive]) else { return false }
                return name.name[article.upperBound...].range(of: typed, options: options) != nil
            }?.id
    }
}

struct DulcetMacAlbumTyping: ViewModifier {
    let model: DulcetLibraryWindowModel
    @State private var names = DulcetMacAlbumNames()

    func body(content: Content) -> some View {
        if DulcetCatalogIndex.isAvailable(for: model.query, albumsSort: model.window?.listOrder ?? "title") {
            content
                .dulcetMacTyping { names.type($0, in: model) }
                .onChange(of: model.window) { _, _ in names.windowChanged(in: model) }
        } else {
            content
        }
    }
}
#endif
