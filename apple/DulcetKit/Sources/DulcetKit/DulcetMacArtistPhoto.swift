#if os(macOS)
import SwiftUI

/// An artist's page on the Mac: their photo across the column, up under the toolbar, with the name, Play
/// and Shuffle over its bottom, as in Music. It scrolls away with the page, and the toolbar then takes
/// the name. Beside the list of artists the page keeps the smaller header.
struct DulcetMacArtistPhotoPage<Hero: View, MenuItems: View, Content: View>: View {
    let title: String
    /// Given the photo's height and the toolbar's bottom edge, both from the top of the window.
    @ViewBuilder let hero: (_ height: CGFloat, _ barBottom: CGFloat) -> Hero
    @ViewBuilder let menu: () -> MenuItems
    @ViewBuilder let content: (CGFloat) -> Content
    @State private var titleInBar = false

    /// Before macOS 26 the toolbar has no glass to keep its buttons readable over a photo.
    private var runsUnderToolbar: Bool {
        if #available(macOS 26, *) { true } else { false }
    }

    var body: some View {
        GeometryReader { geometry in
            let barBottom = runsUnderToolbar ? geometry.safeAreaInsets.top : 0
            let height = DulcetArtistHeroLayout.macHeight(width: geometry.size.width, pageHeight: geometry.size.height + barBottom)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    hero(height, barBottom)
                    VStack(alignment: .leading, spacing: DulcetSpacing.md) { content(geometry.size.width) }
                        .padding(.horizontal, DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width))
                        .padding(.vertical, DulcetSpacing.md)
                        .frame(maxWidth: .infinity, alignment: .topLeading)
                        .dulcetForeground(.primaryTextOnWindow)
                }
            }
            .coordinateSpace(name: DulcetArtistHeroLayout.scrollSpace)
            .ignoresSafeArea(.container, edges: runsUnderToolbar ? .top : [])
            .modifier(DulcetMacPhotoUnderToolbar(isUnder: runsUnderToolbar && !titleInBar))
            .onPreferenceChange(DulcetDetailTitleBottom.self) { bottom in
                let inBar = DulcetArtistHeroLayout.titleBelongsInBar(nameBottom: bottom, barBottom: barBottom)
                if inBar != titleInBar { titleInBar = inBar }
            }
        }
        .background(Color.dulcetWindow)
        .dulcetDetailNavigationTitle(title, visible: titleInBar)
        .toolbar {
            if !title.isEmpty {
                ToolbarItem(placement: .primaryAction) {
                    // On its glass over the photo the symbol turns light or dark with what is behind it;
                    // a colour set here would hold it to one.
                    Menu(DulcetStrings.more, systemImage: "ellipsis", content: menu)
                        .tint(runsUnderToolbar && !titleInBar ? nil : .primary)
                        .accessibilityLabel(DulcetStrings.more)
                        .accessibilityIdentifier("dulcet.artist.more")
                }
            }
        }
    }
}

/// While the photo is behind the toolbar, the toolbar is clear and its buttons stand on their own glass.
private struct DulcetMacPhotoUnderToolbar: ViewModifier {
    let isUnder: Bool

    func body(content: Content) -> some View {
        if #available(macOS 26, *) {
            content
                .scrollEdgeEffectHidden(isUnder, for: .top)
                .toolbarBackgroundVisibility(isUnder ? .hidden : .automatic, for: .windowToolbar)
                .background { DulcetToolbarOverPicture(isOver: isUnder).accessibilityHidden(true) }
        } else {
            content
        }
    }
}

/// Play and Shuffle under the artist's name, on the photo.
struct DulcetMacArtistPhotoActions: View {
    let isEnabled: Bool
    let isPlaying: Bool
    let play: () -> Void
    let shuffle: () -> Void

    var body: some View {
        HStack(spacing: DulcetSpacing.sm) {
            DulcetHeaderPlayAction(isEnabled: isEnabled, isCollectionAction: true, isPlaying: isPlaying, action: play)
                .accessibilityIdentifier("dulcet.artist.play")
            Button(action: shuffle) { Label(DulcetStrings.shuffle, systemImage: "shuffle") }
                .labelStyle(DulcetMacCollectionActionLabelStyle())
                .modifier(DulcetHeroButtonStyle(prominent: false, shape: .capsule))
                // The app's accent would fill the glass, and Play is the one filled button.
                .tint(nil)
                .controlSize(.large)
                .disabled(!isEnabled)
                .accessibilityIdentifier("dulcet.artist.shuffle")
        }
    }
}
#endif
