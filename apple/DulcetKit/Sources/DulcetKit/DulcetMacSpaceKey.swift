#if os(macOS)
import AppKit
import SwiftUI

/// Space plays and pauses wherever the keyboard is in the window, as in Music, except in a text field.
/// AppKit's lists take a typed space for their type-to-select, and with keyboard navigation on SwiftUI
/// hands the keyboard to a button whenever a page opens, so Space pressed that button instead. This
/// offers Space to the Playback menu first. A control the person reached with Tab keeps it, since
/// Space is how the keyboard presses one.
struct DulcetMacSpaceKey: NSViewRepresentable {
    func makeNSView(context: Context) -> DulcetMacSpaceKeyView { DulcetMacSpaceKeyView() }
    func updateNSView(_ view: DulcetMacSpaceKeyView, context: Context) {}
    static func dismantleNSView(_ view: DulcetMacSpaceKeyView, coordinator: ()) { view.stop() }
}

final class DulcetMacSpaceKeyView: NSView {
    private var monitor: Any?
    /// Tab moved the keyboard last: the control it reached answers Space until another key or a click.
    private var reachedByTab = false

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

    /// The event, or nil once the menu took it. Holding Space down counts as one press.
    func handle(_ event: NSEvent) -> NSEvent? {
        guard let window, event.windowNumber == window.windowNumber else { return event }
        guard event.type == .keyDown, event.charactersIgnoringModifiers == " ",
              event.modifierFlags.isDisjoint(with: [.command, .control, .option, .shift]) else {
            reachedByTab = event.type == .keyDown && event.keyCode == Self.tabKey
            return event
        }
        let responder = window.firstResponder
        if responder is NSText || (reachedByTab && !(responder is NSTableView)) { return event }
        if event.isARepeat { return nil }
        return NSApp.mainMenu?.performKeyEquivalent(with: event) == true ? nil : event
    }

    private static let tabKey: UInt16 = 48
}
#endif
