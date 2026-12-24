#if os(macOS)
import SwiftUI

/// My Library's Recently Added: its albums under when they were added, or in one grid while the server
/// does not say when.
struct DulcetMacRecentlyAddedGrid: View {
    let albums: [DulcetReaderItem]
    let added: [String: Date]
    let width: CGFloat

    var body: some View {
        let groups = DulcetAddedPeriod.groups(albums, added: added)
        if groups.count == 1, groups[0].title == nil {
            grid(albums)
        } else {
            LazyVStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                ForEach(groups) { group in
                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        if let title = group.title {
                            Text(title)
                                .font(.title2.bold())
                                .dulcetForeground(.primaryTextOnWindow)
                                .accessibilityAddTraits(.isHeader)
                        }
                        grid(group.albums)
                    }
                }
            }
        }
    }

    private func grid(_ albums: [DulcetReaderItem]) -> some View {
        DulcetArtworkGrid(items: albums, width: width) { item, _, size in DulcetReaderTile(item: item, width: size) }
    }
}
#endif
