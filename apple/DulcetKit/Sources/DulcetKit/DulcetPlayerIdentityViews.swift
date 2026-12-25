import SwiftUI

// Immersive player labels use primary white rather than the shared library accent. The same
// library navigation and favorite session operations preserve link and pending/held semantics.
struct DulcetPlayerArtistLink: View {
    @Environment(DulcetPresentationStore.self) private var store
    let credits: [DulcetCredit]
    var font: Font = .body
    var onNavigate: () -> Void = {}

    var body: some View {
        let names = DulcetStrings.artistNames(credits.map(\.name))
        let targets = linkTargets
#if os(tvOS)
        plain(names)
#else
        if targets.count == 1, let target = targets.first {
            Button {
                onNavigate()
                store.showArtist(target.id)
            } label: {
                Text(names).font(font)
            }
            .buttonStyle(.plain)
            .dulcetHoverEffect()
            .dulcetForeground(.primaryTextOnWindow)
            .accessibilityAddTraits(.isLink)
            .accessibilityHint(DulcetStrings.goToArtist)
        } else if targets.count > 1 {
            Menu {
                ForEach(targets, id: \.id) { target in
                    Button(target.name) {
                        onNavigate()
                        store.showArtist(target.id)
                    }
                }
            } label: {
                Text(names).font(font)
            }
            .menuStyle(.button)
            .buttonStyle(.plain)
            .dulcetHoverEffect()
            .fixedSize()
            .dulcetForeground(.primaryTextOnWindow)
            .accessibilityHint(DulcetStrings.goToArtist)
        } else {
            plain(names)
        }
#endif
    }

    private func plain(_ names: String) -> some View {
        Text(names)
            .font(font)
            .dulcetForeground(.primaryTextOnWindow)
            .lineLimit(nil)
    }

    private var linkTargets: [(name: String, id: DulcetProviderItemID)] {
        var seen = Set<DulcetProviderItemID>()
        return credits.compactMap { credit in
            guard let id = store.libraryArtistID(for: credit), seen.insert(id).inserted else {
                return nil
            }
            return (credit.name, id)
        }
    }
}


struct DulcetPlayerFavouriteButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let target: DulcetFavouriteTarget
    let published: Bool?
    var title: String = ""
    var size: Font = .body
    var identifier = "dulcet.reader.favorite"
    /// The smallest side of the control's hit area.
    var minimumSide: CGFloat = 32

    var body: some View {
        if let session = store.librarySession {
            let on = session.isFavourite(target.id, published: published)
            let state = session.favouriteState(target)
            Button {
                let accepted = session.toggleFavourite(target, published: published)
                if accepted { DulcetHaptic.favorite.play() }
                DulcetUIProofMarkers.record("favorite:\(identifier):accepted=\(accepted)")
            } label: {
                ZStack(alignment: .bottomTrailing) {
                    Image(systemName: on ? "heart.fill" : "heart")
                        .font(size)
                        .dulcetForeground(.primaryTextOnWindow)
                    // Always present, hidden while settled: inserting it into the label on a
                    // press took accessibility focus off the focused heart on Apple TV while the
                    // focus effect stayed drawn on it (OBSERVED on a tvOS 26.5 simulator), so an
                    // assistive reader lost the control the person had just pressed.
                    Image(systemName: state == .settled || state == .pending ? "clock" : "exclamationmark.circle.fill")
                        .font(.caption2.weight(.bold))
                        .dulcetForeground(.secondaryTextOnWindow)
                        .offset(x: 6, y: 4)
                        .opacity(state == .settled ? 0 : 1)
                        .accessibilityHidden(true)
                }
                .frame(minWidth: minimumSide, minHeight: minimumSide)
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
#if os(macOS)
            .help(on ? DulcetStrings.unfavorite : DulcetStrings.favorite)
#endif
            .accessibilityLabel(on ? DulcetStrings.unfavorite : DulcetStrings.favorite)
            .accessibilityValue(stateDescription(state, title: title, on: on))
            .accessibilityIdentifier(identifier)
        }
    }

    private func stateDescription(_ state: DulcetFavouriteChangeState, title: String, on: Bool) -> String {
        switch state {
        case .settled: on && !title.isEmpty ? DulcetStrings.readerFavoriteAccessibility(title) : ""
        case .pending: DulcetStrings.readerFavoritePending
        case .held: DulcetStrings.readerFavoriteHeld
        }
    }
}

/// The immersive player's heart uses the same favorite session and account guard as library
/// rows. Pending, held and saved changes retain their existing labels and stable identifier.
struct DulcetPlayerNowPlayingFavouriteButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    var size: Font = .body
    var minimumSide: CGFloat = 32

    static let identifier = "dulcet.now-playing.favorite"

    var body: some View {
        if track.streamed != nil {
            DulcetStreamedSongRequest(track: track)
        } else if let favourite = store.nowPlayingFavourite(for: track) {
            DulcetPlayerFavouriteButton(
                target: favourite.target,
                published: favourite.published,
                title: track.title,
                size: size,
                identifier: Self.identifier,
                minimumSide: minimumSide
            )
        }
    }
}

#if os(macOS)
extension View {
    /// The player's Favorite and Rating in the window toolbar, drawn as the player's own white
    /// marks on its backdrop rather than on toolbar glass: over the cover's tint, the glass read as
    /// a dark blob or a white one depending on the panel showing (OBSERVED in macOS captures). The
    /// backdrop runs to the top of the window, with no title over it, as the system player's does.
    func dulcetPlayerWindowToolbar(store: DulcetPresentationStore, track: DulcetTrack) -> some View {
        toolbar {
            // Always there while a track is loaded, as Music's are: disabled where this track
            // cannot be favourited or rated, never removed, so the toolbar does not change shape.
            DulcetPlayerToolbarItems(track: track, isAvailable: store.nowPlayingFavourite(for: track) != nil)
        }
        .dulcetRemovingToolbarTitle()
        .toolbarBackground(.hidden, for: .windowToolbar)
    }

    @ViewBuilder
    private func dulcetRemovingToolbarTitle() -> some View {
        if #available(macOS 26, *) {
            toolbar(removing: .title)
                // The player's scroll view drew a hard line under the toolbar, across only its
                // own column when Up Next sat beside it (OBSERVED in macOS captures).
                .scrollEdgeEffectHidden(true, for: .top)
        } else {
            self
        }
    }
}

private struct DulcetPlayerToolbarItems: ToolbarContent {
    let track: DulcetTrack
    let isAvailable: Bool

    var body: some ToolbarContent {
        if #available(macOS 26, *) {
            // With no title there is nothing to push them to the trailing edge.
            ToolbarSpacer(.flexible)
            ToolbarItem(placement: .primaryAction) { heart }
                .sharedBackgroundVisibility(.hidden)
            ToolbarItem(placement: .primaryAction) { rating }
                .sharedBackgroundVisibility(.hidden)
        } else {
            ToolbarItem(placement: .primaryAction) { heart }
            ToolbarItem(placement: .primaryAction) { rating }
        }
    }

    @ViewBuilder
    private var heart: some View {
        if isAvailable || track.streamed != nil {
            DulcetPlayerNowPlayingFavouriteButton(track: track, size: .title3)
                .environment(\.colorScheme, .dark)
        } else {
            Button {} label: {
                Image(systemName: "heart")
                    .font(.title3)
                    .dulcetForeground(.primaryTextOnWindow)
                    .frame(minWidth: 32, minHeight: 32)
            }
            .buttonStyle(.borderless)
            .disabled(true)
            .accessibilityLabel(DulcetStrings.favorite)
            .accessibilityIdentifier(DulcetPlayerNowPlayingFavouriteButton.identifier)
            .environment(\.colorScheme, .dark)
        }
    }

    private var rating: some View {
        Menu {
            DulcetRatingMenu(target: .init(kind: .track, id: track.id), published: nil)
        } label: {
            Label(DulcetStrings.readerRating, systemImage: "star")
                .font(.title3)
                .dulcetForeground(.primaryTextOnWindow)
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .tint(.white)
        .disabled(!isAvailable)
        .environment(\.colorScheme, .dark)
        .frame(minWidth: 32, minHeight: 32)
        .accessibilityIdentifier("dulcet.now-playing.toolbar.more")
    }
}
#endif

#if os(iOS)
/// The player's title on one line. One longer than the line rests on its beginning, glides past and starts
/// again, as the system player's does. With Reduce Motion, and at accessibility sizes, it breaks into a few lines.
struct DulcetGlidingTitle: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let title: String
    @State private var length: CGFloat = 0
    @State private var room: CGFloat = 0
    @State private var travelled: CGFloat = 0

    private static let gap = DulcetSpacing.xxl
    private static let fade = DulcetSpacing.md
    private static let rest: Duration = .seconds(3)
    private static let pointsPerSecond: CGFloat = 30 // design-token: allow a speed, not a size

    private struct Run: Equatable { let title: String; let length: CGFloat; let glides: Bool }

    private var glides: Bool { room > 0 && length > room }

    var body: some View {
        if reduceMotion || dynamicTypeSize.isAccessibilitySize {
            // The rest of it would come out of the cover.
            words.lineLimit(dynamicTypeSize.isAccessibilitySize ? 3 : 2).fixedSize(horizontal: false, vertical: true)
        } else {
            words
                .lineLimit(1)
                .opacity(glides ? 0 : 1)
                .frame(maxWidth: .infinity, alignment: .leading)
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { room = $0 }
                .background(alignment: .leading) {
                    words.fixedSize().hidden()
                        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { length = $0 }
                }
                .overlay(alignment: .leading) {
                    if glides {
                        HStack(spacing: Self.gap) { words; words }
                            .fixedSize()
                            .offset(x: -travelled)
                    }
                }
                .mask { edges }
                .task(id: Run(title: title, length: length, glides: glides)) { await glide() }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(title)
                .accessibilityAddTraits(.isStaticText)
        }
    }

    private var words: some View { Text(title).font(.title2.weight(.bold)) }

    /// The title leaves through the margin at its left, so its first letters are whole while it rests.
    private var edges: some View {
        HStack(spacing: 0) {
            LinearGradient(colors: [.clear, .black], startPoint: .leading, endPoint: .trailing).frame(width: Self.fade)
            Color.black
            LinearGradient(colors: [.black, glides ? .clear : .black], startPoint: .leading, endPoint: .trailing)
                .frame(width: Self.fade)
        }
        .padding(.leading, -Self.fade)
    }

    private func glide() async {
        travelled = 0
        guard glides else { return }
        let way = length + Self.gap
        let seconds = way / Self.pointsPerSecond
        while !Task.isCancelled {
            guard (try? await Task.sleep(for: Self.rest)) != nil else { return }
            withAnimation(.linear(duration: seconds)) { travelled = way }
            guard (try? await Task.sleep(for: .seconds(seconds))) != nil else { return }
            var still = Transaction()
            still.disablesAnimations = true
            withTransaction(still) { travelled = 0 }
        }
    }
}
#endif
