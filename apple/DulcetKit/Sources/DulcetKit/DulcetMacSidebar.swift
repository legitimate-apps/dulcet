#if os(macOS)
import SwiftUI

/// The Mac window's sidebar.
struct DulcetMacSidebar: View {
    @Bindable var store: DulcetPresentationStore
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ScaledMetric(relativeTo: .body) private var rowHeight = DulcetMetrics.macSidebarRowHeight
    @ScaledMetric(relativeTo: .subheadline) private var headingHeight = DulcetMetrics.macSidebarHeadingHeight

    /// The column takes more room at the accessibility text sizes: at the default width the rows'
    /// labels wrapped inside words ("Li-brary").
    private var columnWidth: (min: CGFloat, ideal: CGFloat, max: CGFloat) {
        dynamicTypeSize.isAccessibilitySize ? (360, 440, 560) : (DulcetMetrics.sidebarMinWidth, 232, 300)
    }

    var body: some View {
        VStack(spacing: 0) {
            DulcetMacSidebarOutline(
                sections: [DulcetMacSidebarSection(id: .places, entries: places)],
                selection: selection,
                collapsed: [],
                rowHeight: rowHeight,
                headingHeight: headingHeight,
                onChoose: choose,
                onCollapse: { _, _ in }
            ) { _, entry, isLit in
                if let entry { DulcetMacSidebarLabel(entry: entry, isLit: isLit) }
            }
            .ignoresSafeArea(.container, edges: .top)
            DulcetSidebarServerStatus(store: store)
        }
        .navigationSplitViewColumnWidth(min: columnWidth.min, ideal: columnWidth.ideal, max: columnWidth.max)
    }

    private var places: [DulcetMacSidebarEntry] {
        let offersWishlist = store.librarySession?.discoverPublication?.access.showsWishlistDestination == true
        return [.place(.listenNow), .place(.browse), .place(.radio), .place(.library)]
            + (offersWishlist ? [.wishlist] : [])
            + [.place(.search), .place(.nowPlaying)]
    }

    private var selection: DulcetMacSidebarRow {
        if store.selectedDestination == .library, store.readerPath.first == .wishlist { return .page(.wishlist) }
        return .destination(store.selectedDestination)
    }

    private func choose(_ row: DulcetMacSidebarRow) {
        switch row {
        case let .destination(destination): store.navigate(to: destination)
        case let .page(route): store.showReaderPage(route)
        }
    }
}

private extension DulcetMacSidebarEntry {
    static func place(_ destination: DulcetSidebarDestination) -> Self {
        Self(id: ID(section: .places, row: .destination(destination)), title: destination.windowTitle,
             symbol: destination.symbolName, identifier: "dulcet.sidebar.\(destination.rawValue)")
    }

    static var wishlist: Self {
        Self(id: ID(section: .places, row: .page(.wishlist)), title: DulcetStrings.wishlist,
             symbol: "bookmark", identifier: "wishlist.destination")
    }
}

private struct DulcetMacSidebarLabel: View {
    let entry: DulcetMacSidebarEntry
    let isLit: Bool
    @ScaledMetric(relativeTo: .body) private var iconColumnWidth = DulcetMetrics.macSidebarIconColumnWidth

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            Image(systemName: entry.symbol)
                .frame(width: iconColumnWidth)
                .accessibilityHidden(true)
            Text(entry.title).lineLimit(1)
            Spacer(minLength: 0)
        }
        .dulcetForeground(isLit ? .accentTextOnSidebarSelection : .primaryTextOnWindow)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
        .accessibilityLabel(entry.title)
        .accessibilityIdentifier(entry.identifier)
    }
}
#endif
