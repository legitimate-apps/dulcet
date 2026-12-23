import SwiftUI

#if os(macOS)
import AVKit

/// Keep the system route picker and its menu, in the colour of the controls beside it.
/// The shared picker accepts a tint on iOS; AppKit exposes a separate per-state color API.
struct DulcetPlayerRoutePicker: NSViewRepresentable {
    var color = NSColor.white
    var onOpen: () -> Void = {}

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeNSView(context: Context) -> AVRoutePickerView {
        let view = AVRoutePickerView()
        view.delegate = context.coordinator
        view.isRoutePickerButtonBordered = false
        apply(to: view)
        return view
    }

    func updateNSView(_ view: AVRoutePickerView, context: Context) {
        context.coordinator.onOpen = onOpen
        apply(to: view)
    }

    final class Coordinator: NSObject, AVRoutePickerViewDelegate {
        var onOpen: () -> Void = {}

        func routePickerViewWillBeginPresentingRoutes(_ routePickerView: AVRoutePickerView) { onOpen() }
    }

    private func apply(to view: AVRoutePickerView) {
        for state in [AVRoutePickerView.ButtonState.normal, .normalHighlighted, .active, .activeHighlighted] {
            view.setRoutePickerButtonColor(color, for: state)
        }
        view.setAccessibilityLabel(DulcetQueueStrings.airPlay)
        view.setAccessibilityIdentifier("dulcet.player.airPlay")
    }
}
#endif
