#if os(iOS)
import Observation
import SwiftUI

/// The artist chosen in a list of names that has its page beside it. A row chooses instead of opening a page.
@MainActor
@Observable
final class DulcetPadChoice {
    var chosen: DulcetProviderItemID?
    fileprivate(set) var isBeside = false
    /// The artist a list opens on again, until its names have been scrolled there.
    var returnsTo: DulcetProviderItemID?
    /// Turning an iPad makes the page anew: each list opens again on the artist it was left on.
    fileprivate static var left: [String: DulcetProviderItemID] = [:]
}

extension EnvironmentValues {
    @Entry var dulcetPadChoice: DulcetPadChoice?
}

/// Artists on a wide iPad: the names, and beside them the page of the one chosen, as in Music. In a narrow window,
/// on iPhone and at the largest text sizes the names have the page to themselves and open the artist's.
struct DulcetPadArtistColumns<Names: View>: View {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    var isArtists = true
    /// Which list this is, for coming back to the artist chosen in it.
    let list: String
    let artists: [DulcetReaderItem]
    /// Its artists are all there from the start; the server's are read as they are needed.
    var isMyLibrary = false
    let title: String
    @ViewBuilder let names: () -> Names
    @State private var choice = DulcetPadChoice()

    var body: some View {
        if isArtists, UIDevice.current.userInterfaceIdiom == .pad {
            GeometryReader { geometry in
                let isBeside = horizontalSizeClass == .regular && !dynamicTypeSize.isAccessibilitySize && !artists.isEmpty
                    && geometry.size.width >= DulcetMetrics.padArtistColumnsMinWidth
                HStack(spacing: 0) {
                    names()
                        .environment(\.dulcetPadChoice, choice)
                        .frame(width: isBeside ? min(geometry.size.width / 3, DulcetMetrics.padArtistListWidth) : geometry.size.width)
                    if isBeside {
                        Divider().ignoresSafeArea()
                        Group {
                            if let chosen = choice.chosen {
                                page(chosen).id(chosen)
                            } else {
                                Color.dulcetWindow
                            }
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                }
                .onChange(of: isBeside, initial: true) { _, beside in
                    choice.isBeside = beside
                    guard beside, choice.chosen == nil, let first = artists.first?.id else { return }
                    guard let left = DulcetPadChoice.left[list], left != first,
                          left.providerInstanceID == first.providerInstanceID,
                          !isMyLibrary || artists.contains(where: { $0.id == left })
                    else { choice.chosen = first; return }
                    choice.chosen = left
                    choice.returnsTo = left
                }
                .onChange(of: choice.chosen) { _, chosen in DulcetPadChoice.left[list] = chosen }
                .modifier(DulcetPadNoBarTitle(isOn: isBeside))
            }
            .background(Color.dulcetWindow)
        } else {
            names()
        }
    }

    /// My Library's artists open on what the person has of them; the server's on everything there is.
    @ViewBuilder private func page(_ id: DulcetProviderItemID) -> some View {
        if isMyLibrary {
            DulcetLibraryArtistPage(id: id, listTitle: title)
        } else {
            DulcetReaderArtistPage(id: id, listTitle: title)
        }
    }
}

/// The names have their title above them, and the bar has none: it would stand over the artist's page.
private struct DulcetPadNoBarTitle: ViewModifier {
    let isOn: Bool

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.toolbar(removing: isOn ? .title : nil)
        } else {
            content
        }
    }
}
#endif
