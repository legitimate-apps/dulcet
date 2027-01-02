#if os(tvOS)
import SwiftUI

/// Library on Apple TV, as in Music there: the libraries' pages in a narrow column, and beside it the one
/// the remote rests on, with its covers in sight at once.
struct DulcetTVLibraryView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    /// The page that shows: the first one of Library's path.
    let row: DulcetReaderRoute
    @FocusState private var focused: DulcetReaderRoute?

    /// How long the remote rests on a row before its page opens, so that passing by opens none.
    private static let rest: Duration = .milliseconds(220)

    private struct Place: Identifiable {
        let title: String?
        let rows: [DulcetReaderRoute]
        var id: DulcetReaderRoute { rows[0] }
    }

    private var places: [Place] {
        let own: [DulcetReaderRoute] = [.recent, .playlists, .artists, .albums, .songs].map(DulcetReaderRoute.myLibrarySection)
            + (store.downloadsEnabled ? [.downloaded] : [])
        guard store.libraryIsPicked else {
            return [Place(title: nil, rows: own + [.section(.genres), .section(.favourites)])]
        }
        let server: [DulcetMyLibrarySection] = (store.hasServerPlaylists ? [.playlists] : []) + [.artists, .albums, .songs]
        return [
            Place(title: DulcetLibraryPlace.myLibrary.title, rows: own + [.section(.favourites)]),
            Place(title: DulcetLibraryPlace.server.title, rows: server.map(DulcetReaderRoute.serverSection) + [.section(.genres)]),
        ]
    }

    var body: some View {
        HStack(alignment: .top, spacing: 0) {
            column.frame(width: DulcetMetrics.tvLibraryColumnWidth)
            DulcetReaderRouteView(route: row)
                .environment(\.dulcetReaderPage, row)
                .environment(\.dulcetStandsBesideColumn, true)
                .id(row)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .focusSection()
                // Back leaves the covers for the column, and the column for the app's sections.
                .onExitCommand { focused = row }
        }
        // Down from the bar comes to the column too, though the covers lie nearer.
        .focusSection()
        .defaultFocus($focused, row, priority: .userInitiated)
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetNavigationTitle(DulcetStrings.library)
        .accessibilityIdentifier("dulcet.myLibrary")
        .task(id: focused) {
            guard let focused, focused != row, (try? await Task.sleep(for: Self.rest)) != nil else { return }
            store.openLibraryRow(focused, atFirstPage: true)
        }
        .onAppear {
            refresh()
            claimArrivalFocus()
        }
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in refresh() }
        .onChange(of: arrivalFocus?.wantsSectionFocus == true) { _, wants in
            if wants { claimArrivalFocus() }
        }
        .onChange(of: focused) { _, current in
            if current != nil { arrivalFocus?.sectionControlFocused() }
        }
    }

    private var column: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                ForEach(places) { place in
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        if let title = place.title {
                            Text(title)
                                .font(.caption.weight(.semibold))
                                .dulcetForeground(.secondaryTextOnWindow)
                                .padding(.leading, DulcetTVFocusedRowButtonStyle.plateInset)
                                .accessibilityAddTraits(.isHeader)
                        }
                        ForEach(place.rows, id: \.self, content: link)
                    }
                }
            }
            .padding(.vertical, DulcetSpacing.md)
            // The plate and its shadow stand clear of the column's edge.
            .padding(.trailing, DulcetSpacing.md)
        }
        .scrollClipDisabled()
        .focusSection()
        // From the covers the remote comes back to the row whose page is showing, not to the nearest one.
        .defaultFocus($focused, row, priority: .userInitiated)
    }

    private func link(_ route: DulcetReaderRoute) -> some View {
        let name = route.libraryRowName
        return Button { store.enterLibraryRow(route) } label: {
            HStack(spacing: DulcetSpacing.sm) {
                Image(systemName: name.symbol).frame(width: DulcetMetrics.tvLibrarySymbolWidth)
                Text(name.title).lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                Spacer(minLength: 0)
            }
            .font(.callout)
            .padding(.vertical, DulcetSpacing.xs)
        }
        .buttonStyle(DulcetTVFocusedRowButtonStyle(placement: .column(isChosen: route == row)))
        .focused($focused, equals: route)
        .accessibilityIdentifier(name.identifier)
        .accessibilityAddTraits(route == row ? .isSelected : [])
    }

    private func claimArrivalFocus() {
        guard let arrivalFocus, arrivalFocus.pending, store.readerPath == [row] else { return }
        focused = row
    }

    private func refresh() { (store.librarySession?.reader as? any DulcetMyLibraryReading)?.refreshMyLibrary() }
}

private struct DulcetStandsBesideColumnKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    /// The page stands beside Library's column and not alone on the screen.
    var dulcetStandsBesideColumn: Bool {
        get { self[DulcetStandsBesideColumnKey.self] }
        set { self[DulcetStandsBesideColumnKey.self] = newValue }
    }
}

/// The first line of one of Library's pages: its name, and at the far end what orders it. A page alone on
/// the screen has its name in the bar.
struct DulcetTVPageHeading<Controls: View>: View {
    @Environment(\.dulcetStandsBesideColumn) private var standsBesideColumn
    let title: String
    @ViewBuilder let controls: Controls

    var body: some View {
        if standsBesideColumn {
            HStack(spacing: DulcetSpacing.sm) {
                Text(title)
                    .font(.title3.weight(.bold))
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: DulcetSpacing.md)
                controls
            }
            .frame(minHeight: DulcetMetrics.tvPageHeadingHeight)
        } else {
            controls
        }
    }
}

extension DulcetTVPageHeading where Controls == EmptyView {
    init(title: String) { self.init(title: title) { EmptyView() } }
}
#endif
