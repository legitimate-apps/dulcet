#if os(macOS)
import AppKit
import SwiftUI

/// Space plays and pauses wherever the keyboard is in the window, as in Music, except in a text field and
/// on a control with the focus ring, which Space presses. AppKit's lists take a typed space for their
/// type-to-select, so this offers it to the Playback menu first.
///
/// With keyboard navigation on, SwiftUI also gives the ring away by itself when the view that had it goes
/// away: after a click on a song, Back put it on the page's first album, and Space opened that album. So
/// only a control reached with Tab takes Space, and a page opens without a ring, as Music's pages do.
struct DulcetMacSpaceKey: View {
    let store: DulcetPresentationStore

    var body: some View {
        DulcetMacSpaceKeyMonitor(page: .init(destination: store.selectedDestination, path: store.readerPath))
    }
}

struct DulcetMacPageInWindow: Equatable {
    let destination: DulcetSidebarDestination
    let path: [DulcetReaderRoute]
}

private struct DulcetMacSpaceKeyMonitor: NSViewRepresentable {
    let page: DulcetMacPageInWindow

    func makeNSView(context: Context) -> DulcetMacSpaceKeyView { DulcetMacSpaceKeyView() }
    func updateNSView(_ view: DulcetMacSpaceKeyView, context: Context) { view.show(page) }
    static func dismantleNSView(_ view: DulcetMacSpaceKeyView, coordinator: ()) { view.stop() }
}

final class DulcetMacSpaceKeyView: NSView {
    private var monitor: Any?
    private var page: DulcetMacPageInWindow?
    /// The control Tab reached. It answers Space for as long as it keeps the keyboard.
    private weak var reached: NSResponder?
    private var tabWasPressed = false

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        stop()
        guard window != nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .leftMouseDown]) { [weak self] event in
            guard let self else { return event }
            return self.handle(event)
        }
    }

    func stop() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
    }

    /// Takes the keyboard from the page that is left before SwiftUI passes it to a control of the next one.
    /// A list or a text field keeps it, and so does everything while VoiceOver follows the keyboard.
    func show(_ page: DulcetMacPageInWindow) {
        defer { self.page = page }
        guard let window, self.page != nil, self.page != page, !NSWorkspace.shared.isVoiceOverEnabled,
              let holder = window.firstResponder as? NSView, !(holder is NSText), !(holder is NSTableView) else { return }
        window.makeFirstResponder(nil)
    }

    /// The event, or nil once the menu took it. Holding Space down counts as one press.
    func handle(_ event: NSEvent) -> NSEvent? {
        guard let window, event.windowNumber == window.windowNumber else { return event }
        let responder = window.firstResponder
        if tabWasPressed { reached = responder }
        tabWasPressed = event.type == .keyDown && event.keyCode == Self.tabKey
        guard event.type == .keyDown, event.charactersIgnoringModifiers == " ",
              event.modifierFlags.isDisjoint(with: [.command, .control, .option, .shift]) else { return event }
        if responder is NSText { return event }
        if !(responder is NSTableView), responder === reached || NSWorkspace.shared.isVoiceOverEnabled { return event }
        if event.isARepeat { return nil }
        return NSApp.mainMenu?.performKeyEquivalent(with: event) == true ? nil : event
    }

    private static let tabKey: UInt16 = 48
}
#endif
