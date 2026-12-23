#if os(macOS)
import SwiftUI

/// Fills the space it is given, and names `smallest` as the least it needs without asking what is in it.
///
/// On every change of page the window and the split view measured the whole page to learn how small they may
/// get: about 45 of the 370 ms Songs took to open (OBSERVED in a time profile, macOS 26.7), for an answer
/// that is always the same.
struct DulcetMacSetSize: Layout {
    var smallest = CGSize.zero

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
        CGSize(width: max(proposal.width ?? 0, smallest.width), height: max(proposal.height ?? 0, smallest.height))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) {
        for subview in subviews { subview.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size)) }
    }

    func explicitAlignment(of guide: HorizontalAlignment, in bounds: CGRect, proposal: ProposedViewSize,
                           subviews: Subviews, cache: inout Void) -> CGFloat? { nil }
    func explicitAlignment(of guide: VerticalAlignment, in bounds: CGRect, proposal: ProposedViewSize,
                           subviews: Subviews, cache: inout Void) -> CGFloat? { nil }
}
#endif
