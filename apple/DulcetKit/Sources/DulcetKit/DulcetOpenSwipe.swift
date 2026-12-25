#if os(iOS)
import SwiftUI
import UIKit

/// The row whose swipe actions are showing.
///
/// A list closes them at the next touch elsewhere, but not when that touch lands on another row that is a
/// button from edge to edge, as a song's is: the song played and the first row stayed open (OBSERVED on iOS 27).
@MainActor
enum DulcetOpenSwipe {
    private static var isShowing = false

    static func changed(_ shows: Bool) { isShowing = shows }

    /// Closes the open row, if there is one. A list has no call for it, and leaves no row open once it edits.
    @discardableResult static func close() -> Bool {
        guard isShowing else { return false }
        isShowing = false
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
    @ViewBuilder func dulcetRowSwipe<Actions: View>(edge: HorizontalEdge, allowsFullSwipe: Bool,
                                                    @ViewBuilder actions: () -> Actions) -> some View {
        if #available(iOS 27, *) {
            swipeActions(edge: edge, allowsFullSwipe: allowsFullSwipe, content: actions) { DulcetOpenSwipe.changed($0) }
        } else {
            swipeActions(edge: edge, allowsFullSwipe: allowsFullSwipe, content: actions)
        }
    }
}
#endif
