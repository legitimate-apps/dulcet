import SwiftUI

extension View {
    /// The toolbar of a page that names itself: no title, and nothing veils what scrolls under the window's top.
    @ViewBuilder func dulcetMacTitleHeadsPage() -> some View {
#if os(macOS)
        if #available(macOS 26, *) {
            toolbar(removing: .title).scrollEdgeEffectHidden(true, for: .top)
        } else if #available(macOS 15, *) {
            toolbar(removing: .title)
        } else {
            self
        }
#else
        self
#endif
    }
}

#if os(macOS)
/// "Home", large at the top of its page, as in Music.
struct DulcetMacPageHeading: View {
    let title: String
    @ScaledMetric(relativeTo: .largeTitle) private var size = DulcetMetrics.macPageHeadingSize

    var body: some View {
        // Before macOS 15 a title can't leave the toolbar, and one is enough.
        if #available(macOS 15, *) {
            Text(title)
                .font(.system(size: size, weight: .bold))
                .accessibilityAddTraits(.isHeader)
                .padding(.top, -DulcetMetrics.macPageHeadingRise)
                .padding(.bottom, DulcetSpacing.md)
        }
    }
}
#endif
