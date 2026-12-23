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
struct DulcetMacSpaceKey: NSViewRepresentable {
    let store: DulcetPresentationStore

    func makeNSView(context: Context) -> DulcetMacSpaceKeyView {
        let view = DulcetMacSpaceKeyView()
        store.pageWillShow = { [weak view] in view?.pageWillShow() }
        view.songIsSelected = { [weak store] in store?.songSelection.selected != nil }
        return view
    }

    func updateNSView(_ view: DulcetMacSpaceKeyView, context: Context) {}
    static func dismantleNSView(_ view: DulcetMacSpaceKeyView, coordinator: ()) { view.stop() }
}

final class DulcetMacSpaceKeyView: NSView {
    private var monitor: Any?
    /// The control Tab reached. It answers Space for as long as it keeps the keyboard.
    private weak var reached: NSResponder?
    private var tabWasPressed = false
    /// Whether the song a page opened to show has the keyboard.
    var songIsSelected: () -> Bool = { false }
    private var responder: NSKeyValueObservation?
    /// From the change of page until SwiftUI has passed the keyboard on, the person acts, or half a second.
    private var pageIsOpening = false

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        stop()
        guard window != nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .leftMouseDown]) { [weak self] event in
            guard let self else { return event }
            return self.handle(event)
        }
        responder = window?.observe(\.firstResponder) { [weak self] _, _ in
            MainActor.assumeIsolated { self?.keyboardMoved() }
        }
    }

    func stop() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
        responder = nil
    }

    /// The control or page with the keyboard. A list or a text field keeps it when another page opens, and
    /// with VoiceOver, which follows the keyboard, everything does.
    private var holder: NSView? {
        guard !NSWorkspace.shared.isVoiceOverEnabled, let view = window?.firstResponder as? NSView,
              !(view is NSText), !(view is NSTableView) else { return nil }
        return view
    }

    /// Takes the keyboard from the page that goes. SwiftUI still passes it on when it removes that page's
    /// views; ``keyboardMoved()`` undoes that one move.
    func pageWillShow() {
        pageIsOpening = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in self?.pageIsOpening = false }
        if holder != nil { window?.makeFirstResponder(nil) }
    }

    private func keyboardMoved() {
        guard pageIsOpening, let given = holder else { return }
        pageIsOpening = false
        // After SwiftUI's own update, which is still setting the focus.
        DispatchQueue.main.async { [weak self] in
            guard let self, self.holder === given, !self.songIsSelected() else { return }
            self.window?.makeFirstResponder(nil)
        }
    }

    /// The event, or nil once the menu took it. Holding Space down counts as one press.
    func handle(_ event: NSEvent) -> NSEvent? {
        guard let window, event.windowNumber == window.windowNumber else { return event }
        pageIsOpening = false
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
