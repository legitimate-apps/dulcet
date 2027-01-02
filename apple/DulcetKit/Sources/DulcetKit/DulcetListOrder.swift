import Foundation

/// An order a list can be put in, and its other way round.
public struct DulcetListOrder: Hashable, Sendable {
    public enum Kind: String, CaseIterable, Identifiable, Sendable {
        case recentlyAdded, recentlyPlayed, mostPlayed, recentlyUpdated, releaseDate, title, artist
        public var id: String { rawValue }

        /// What the core calls it, and what it calls it turned round.
        fileprivate var names: (onward: String, back: String) {
            switch self {
            case .recentlyAdded: ("recentlyAdded", "recentlyAddedAscending")
            case .recentlyPlayed: ("lastPlayed", "lastPlayedAscending")
            case .mostPlayed: ("mostPlayed", "leastPlayed")
            case .recentlyUpdated: ("recentlyUpdated", "recentlyUpdatedAscending")
            case .releaseDate: ("releaseDate", "releaseDateAscending")
            case .title: ("title", "titleDescending")
            case .artist: ("artist", "artistDescending")
            }
        }
    }

    public let kind: Kind
    public let isReversed: Bool

    public init(_ kind: Kind, isReversed: Bool = false) {
        self.kind = kind
        self.isReversed = isReversed
    }

    /// Nil for an order only the headings of the Mac's table of songs ask for.
    public init?(name: String) {
        guard let kind = Kind.allCases.first(where: { $0.names.onward == name || $0.names.back == name }) else { return nil }
        self.init(kind, isReversed: kind.names.back == name)
    }

    public var name: String { isReversed ? kind.names.back : kind.names.onward }
    public var turned: DulcetListOrder { .init(kind, isReversed: !isReversed) }

    public var title: String {
        switch (kind, isReversed) {
        case (.recentlyAdded, false): DulcetStrings.readerSortRecentlyAdded
        case (.recentlyAdded, true): DulcetStrings.orderAddedFirst
        case (.recentlyPlayed, false): DulcetStrings.readerSortRecentlyPlayed
        case (.recentlyPlayed, true): DulcetStrings.orderNotPlayedLately
        case (.mostPlayed, false): DulcetStrings.readerSortMostPlayed
        case (.mostPlayed, true): DulcetStrings.orderLeastPlayed
        case (.recentlyUpdated, false): DulcetStrings.orderRecentlyUpdated
        case (.recentlyUpdated, true): DulcetStrings.orderNotUpdatedLately
        case (.releaseDate, false): DulcetStrings.orderNewest
        case (.releaseDate, true): DulcetStrings.orderOldest
        case (.title, false): DulcetStrings.orderAToZ
        case (.title, true): DulcetStrings.orderZToA
        case (.artist, false): DulcetStrings.readerSortArtist
        case (.artist, true): DulcetStrings.orderArtistZToA
        }
    }
}

/// The orders to choose from for a list, and the one it is in.
public struct DulcetListOrders: Equatable, Sendable {
    public let kinds: [DulcetListOrder.Kind]
    let names: Set<String>

    /// `offered` are the core's names of what this list can be put in on this server; until it has said, all there are for the list.
    public init(category: String, offered: [String]?) {
        let list = category.split(separator: ".").last.map { $0.lowercased() } ?? ""
        let all: [DulcetListOrder.Kind] = switch list {
        case "artists": [.title, .recentlyAdded, .recentlyPlayed, .mostPlayed]
        case "playlists": [.title, .recentlyAdded, .recentlyPlayed, .recentlyUpdated]
        default: [.title, .recentlyAdded, .recentlyPlayed, .mostPlayed, .releaseDate, .artist]
        }
        let offered = offered.flatMap { $0.isEmpty ? nil : Set($0) }
        names = offered ?? Set(all.flatMap { [DulcetListOrder($0).name, DulcetListOrder($0, isReversed: true).name] })
        kinds = all.filter { [names] kind in names.contains(DulcetListOrder(kind).name) }
    }

    public func turns(_ order: DulcetListOrder) -> Bool { names.contains(order.turned.name) }

    /// The order the list is in: the one chosen for it, or by title where it can't be put in that one here.
    /// Nil for one that only the headings of the Mac's table ask for.
    public func chosen(_ saved: String?) -> DulcetListOrder? {
        guard let order = DulcetListOrder(name: saved ?? "title") else { return nil }
        return names.contains(order.name) ? order : .init(.title)
    }
}

#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

extension DulcetListOrder {
    /// The line under an album's title: on iPhone and iPad the artist alone, as in Music, and the year too where
    /// the list goes by it. Nil is the tile's own line, which has both.
    static func albumLine(_ order: String?) -> ((DulcetReaderItem) -> String?)? {
#if os(iOS)
        order?.hasPrefix("releaseDate") == true ? nil : \.artistName
#else
        nil
#endif
    }
}

extension DulcetPresentationStore {
    /// The rows on screen are still in the order before the one just chosen: the server hasn't answered yet.
    func awaitsOrder(_ category: String?, _ model: DulcetLibraryWindowModel) -> Bool {
        guard let category, let window = model.window, window.hasContent, let shown = window.listOrder else { return false }
        let chosen = DulcetListOrders(category: category, offered: window.orders).chosen(librarySession?.libraryDepth.sorts[category])
        return chosen.map { $0.name != shown } ?? false
    }
}

public extension DulcetLibraryWindow {
    /// In the car: these rows are in another order than `chosen`, and the ones in it are on their way.
    func awaits(order chosen: String?) -> Bool {
        guard let chosen, let listOrder, !freshness.isConnectionFailure else { return false }
        return listOrder != chosen
    }
}

extension View {
    /// Rows that are about to give way to another order step back, unless it comes at once.
    func dulcetAwaitingOrder(_ awaits: Bool) -> some View {
        opacity(awaits ? 0.4 : 1)
            .animation(awaits ? .easeOut(duration: 0.25).delay(0.3) : .easeOut(duration: 0.15), value: awaits)
    }
}

#if os(iOS)
/// The orders of a list, in sight under its title: a tap puts the list in one, a tap on the one it is in turns it round.
struct DulcetListOrderBar: View {
    @Environment(DulcetPresentationStore.self) private var store
    let category: String
    var offered: [String]? = nil

    var body: some View {
        let orders = DulcetListOrders(category: category, offered: offered)
        let chosen = orders.chosen(store.librarySession?.libraryDepth.sorts[category])
        if orders.kinds.count > 1 {
            ScrollViewReader { proxy in
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: DulcetSpacing.xs) {
                        ForEach(orders.kinds) { kind in chip(kind, in: orders, chosen: chosen).id(kind) }
                    }
                }
                .scrollClipDisabled()
                // A new order opens the list anew at its top, this row with it.
                .onAppear { if let chosen { proxy.scrollTo(chosen.kind, anchor: .center) } }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel(DulcetStrings.readerSortBy)
            .accessibilityIdentifier("dulcet.library.\(category).orders")
        }
    }

    private func chip(_ kind: DulcetListOrder.Kind, in orders: DulcetListOrders, chosen: DulcetListOrder?) -> some View {
        let isChosen = chosen?.kind == kind
        let order = isChosen ? chosen ?? .init(kind) : .init(kind)
        let turns = isChosen && orders.turns(order)
        return Button {
            guard !isChosen || turns else { return }
            store.librarySession?.setLibraryCategory(category, sort: isChosen ? order.turned.name : order.name)
        } label: {
            HStack(spacing: DulcetSpacing.xxs) {
                Text(order.title)
                if turns {
                    Image(systemName: order.isReversed ? "arrow.up" : "arrow.down")
                        .imageScale(.small)
                        .accessibilityHidden(true)
                }
            }
            .font(.subheadline.weight(.semibold))
            .lineLimit(1)
            .fixedSize()
            .padding(.horizontal, DulcetSpacing.sm)
            .padding(.vertical, DulcetSpacing.xs)
            .dulcetForeground(isChosen ? .accentTextOnAccentTint : .primaryTextOnControl)
            .background(isChosen ? Color.dulcetAccentTint : Color.dulcetControl, in: Capsule())
            .frame(minHeight: DulcetMetrics.minimumTouchTarget)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .sensoryFeedback(.selection, trigger: order)
        .accessibilityAddTraits(isChosen ? .isSelected : [])
        .accessibilityHint(Text(verbatim: turns ? DulcetStrings.orderTurnsHint : String()))
        .accessibilityIdentifier("dulcet.library.\(category).order.\(kind.rawValue)")
    }
}
#endif

/// The orders of a list as a menu's lines, the chosen one checked, and under them its other way round.
struct DulcetListOrderChoices: View {
    @Environment(DulcetPresentationStore.self) private var store
    let category: String
    var offered: [String]? = nil

    var body: some View {
        let name = store.librarySession?.libraryDepth.sorts[category] ?? "title"
        let orders = DulcetListOrders(category: category, offered: offered)
        let chosen = orders.chosen(name)
        Picker(DulcetStrings.readerSortBy, selection: Binding(get: { chosen?.kind }, set: { kind in
            if let kind, kind != chosen?.kind { set(.init(kind)) }
        })) {
            ForEach(orders.kinds) { Text(DulcetListOrder($0).title).tag(Optional($0)) }
#if os(macOS)
            // An order asked for from a heading of the table, so that the menu names it too.
            if chosen == nil, DulcetMacSongColumn.descriptor(for: name) != nil {
                Text(DulcetMacSongColumn.name(ofSort: name)).tag(DulcetListOrder.Kind?.none)
            }
#endif
        }
        .pickerStyle(.inline)
        .labelsHidden()
        if let chosen, orders.turns(chosen) {
            Divider()
            Toggle(DulcetListOrder(chosen.kind, isReversed: true).title, isOn: Binding(get: { chosen.isReversed }, set: { _ in set(chosen.turned) }))
        }
    }

    private func set(_ order: DulcetListOrder) { store.librarySession?.setLibraryCategory(category, sort: order.name) }

    /// What the list is in order of, for the control that opens these.
    static func title(of category: String, offered: [String]?, in store: DulcetPresentationStore) -> String {
        let name = store.librarySession?.libraryDepth.sorts[category] ?? "title"
        if let order = DulcetListOrders(category: category, offered: offered).chosen(name) { return order.title }
#if os(macOS)
        return DulcetMacSongColumn.descriptor(for: name) == nil ? DulcetStrings.readerSortBy : DulcetMacSongColumn.name(ofSort: name)
#else
        return DulcetStrings.readerSortBy
#endif
    }
}

/// All of a list, its favorites, or what is downloaded of it.
struct DulcetListFilterChoices: View {
    @Environment(DulcetPresentationStore.self) private var store
    let category: String

    var body: some View {
        Picker(DulcetStrings.libraryFilter, selection: Binding(get: { store.listFilter(category) }, set: {
            store.librarySession?.setLibraryCategory(category, filter: $0)
        })) {
            Label(DulcetStrings.libraryAll, systemImage: "music.note").tag("all")
            Label(DulcetStrings.libraryFilterFavorites, systemImage: "heart").tag("favorites")
            if store.downloadsEnabled { Label(DulcetStrings.libraryDownloaded, systemImage: "arrow.down.circle").tag("downloaded") }
        }
        .pickerStyle(.inline)
        .labelsHidden()
    }
}

extension DulcetPresentationStore {
    func listFilter(_ category: String) -> String { librarySession?.libraryDepth.filters[category] ?? "all" }

    static func filterTitle(_ value: String) -> String {
        switch value {
        case "favorites": DulcetStrings.libraryFilterFavorites
        case "downloaded": DulcetStrings.libraryDownloaded
        default: DulcetStrings.libraryAll
        }
    }
}

#if os(iOS)
/// A list's filter in the bar, filled while it hides something.
struct DulcetListFilterMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let category: String

    var body: some View {
        let filter = store.listFilter(category)
        Menu { DulcetListFilterChoices(category: category) } label: {
            Label(DulcetStrings.libraryFilter, systemImage: "line.3.horizontal.decrease")
        }
        .tint(filter == "all" ? .primary : .accentColor)
        .accessibilityValue(DulcetPresentationStore.filterTitle(filter))
        .accessibilityIdentifier("dulcet.library.\(category).filter")
    }
}
#elseif os(macOS)
/// A list's order in the Mac's toolbar, by name, with the filter under it where the list has one.
struct DulcetMacListOrderMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let category: String
    var offered: [String]? = nil
    var offersFilter = true
    /// Songs on a server that can't put this many in order.
    var isFixed = false

    var body: some View {
        Menu {
            if isFixed {
                Text(DulcetStrings.librarySongsTooManyToSort)
            } else {
                DulcetListOrderChoices(category: category, offered: offered)
            }
            if offersFilter {
                Divider()
                DulcetListFilterChoices(category: category)
            }
        } label: {
            Label(isFixed ? DulcetStrings.readerSortBy : DulcetListOrderChoices.title(of: category, offered: offered, in: store), systemImage: "arrow.up.arrow.down")
                .labelStyle(.titleAndIcon)
        }
        .help(DulcetStrings.readerSortBy)
        .dulcetToolbarMenuTint()
        .accessibilityLabel(DulcetStrings.readerSortBy)
        .accessibilityValue(DulcetListOrderChoices.title(of: category, offered: offered, in: store))
        .accessibilityIdentifier("dulcet.library.\(category).options")
    }
}
#endif
#endif
