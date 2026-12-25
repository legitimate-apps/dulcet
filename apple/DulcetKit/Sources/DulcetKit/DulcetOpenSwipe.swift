#if os(iOS)
import SwiftUI
import UIKit

/// The row whose swipe actions are showing.
///
/// A list closes them at the next touch elsewhere, but not when that touch lands on another row that is a
/// button from edge to edge, as a song's is: the song played and the first row stayed open (OBSERVED on iOS 27).
/// Such a tap only closes the open row, as in the system's own lists.
@MainActor
enum DulcetOpenSwipe {
    private static var open: UUID?

    static func changed(_ row: UUID, shows: Bool) {
        if shows { open = row } else if open == row { open = nil }
    }

    /// Closes the open row; false when there is none. A list has no call for it, and leaves no row open once it edits.
    static func close() -> Bool {
        guard open != nil else { return false }
        open = nil
        let windows = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap(\.windows)
        for list in windows.flatMap(lists(in:)) where !list.isEditing {
            list.isEditing = true
            list.isEditing = false
        }
        return true
    }

    private static func lists(in view: UIView) -> [UICollectionView] {
        if let list = view as? UICollectionView { return [list] }
        return view.subviews.flatMap(lists(in:))
    }
}

extension View {
    /// Swipe actions of a row that is a button, so that the next tap on another one closes them (iOS 27).
    func dulcetRowSwipe<Actions: View>(edge: HorizontalEdge, allowsFullSwipe: Bool,
                                       @ViewBuilder actions: @escaping () -> Actions) -> some View {
        modifier(DulcetRowSwipe(edge: edge, allowsFullSwipe: allowsFullSwipe, actions: actions))
    }
}

private struct DulcetRowSwipe<Actions: View>: ViewModifier {
    let edge: HorizontalEdge
    let allowsFullSwipe: Bool
    @ViewBuilder let actions: () -> Actions
    @State private var row = UUID()

    func body(content: Content) -> some View {
        if #available(iOS 27, *) {
            content
                .swipeActions(edge: edge, allowsFullSwipe: allowsFullSwipe, content: actions) { DulcetOpenSwipe.changed(row, shows: $0) }
                // A page left with a row open: no tap on the next page is for that row.
                .onDisappear { DulcetOpenSwipe.changed(row, shows: false) }
        } else {
            content.swipeActions(edge: edge, allowsFullSwipe: allowsFullSwipe, content: actions)
        }
    }
}
#endif
