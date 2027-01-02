import SwiftUI
import CoreGraphics

/// A queue row has different space constraints from a library row: its transport stays visible.
/// At accessibility sizes metadata gets the whole column and controls get a separate line.
struct DulcetPlayerQueueRow<MenuActions: View, EditingActions: View>: View {
    let track: DulcetTrack
    /// The queue's header already says "Playing from" this, so a row needn't repeat it as its album.
    var sourceDisplayName: String? = nil
    let accessibilityLayout: Bool
    let isEditing: Bool
    let activationIdentifier: String
    let moreIdentifier: String
    let onActivate: () -> Void
    /// iPhone and iPad: a touch only marks the row, and its play button plays it.
    var entryID: DulcetQueueEntryID? = nil
    /// DJ mode: the song above runs into this one, for so many seconds.
    var together: TimeInterval? = nil
    @ViewBuilder let menuActions: () -> MenuActions
    @ViewBuilder let editingActions: () -> EditingActions
    /// Up Next's grabber, at the trailing edge where the system player's queue has it.
    var reorderHandle: AnyView? = nil
#if os(macOS)
    /// What the row stands on: the list chooses rows, and a chosen one is filled.
    var surface: DulcetTrackRowSurface = .window
#endif
    @Environment(DulcetPresentationStore.self) private var store
    @State private var hovered = false
    @FocusState private var menuFocused: Bool
#if os(iOS)
    @Environment(DulcetQueueMark.self) private var mark: DulcetQueueMark?
#endif

    var body: some View {
        Group {
#if os(tvOS)
            // The plate under the remote holds the whole row, as in every other list, and a long press has the menu.
            Button(action: onActivate) {
                HStack(alignment: accessibilityLayout ? .top : .center, spacing: DulcetSpacing.sm) {
                    // Read from across a room, beside a row this tall.
                    DulcetPlayerQueueArtwork(artwork: track.artwork, size: 88)
                    words
                    Text(track.duration.dulcetDuration).font(.caption.monospacedDigit()).dulcetForeground(.primaryTextOnWindow)
                }
                .padding(.vertical, DulcetSpacing.xxs)
            }
            .buttonStyle(DulcetTVFocusedRowButtonStyle())
            .accessibilityIdentifier(activationIdentifier)
#else
            if accessibilityLayout {
                if isEditing {
                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        activation
                        editingActions()
                    }
                } else {
                    // Words beside their cover, as at every other size: the text stops growing
                    // at this size so the title and artist fit beside More.
                    HStack(alignment: .top, spacing: DulcetSpacing.sm) {
                        DulcetPlayerQueueArtwork(artwork: track.artwork, size: 48)
#if os(iOS)
                        activation
#else
                        VStack(alignment: .leading, spacing: 4) {
                            activation
                            Text(track.duration.dulcetDuration).font(.caption).dulcetForeground(.primaryTextOnWindow)
                        }
#endif
#if os(iOS)
                        if isMarked { playButton } else { more }
#else
                        more
#endif
                    }
                }
            } else {
                HStack(spacing: DulcetSpacing.sm) {
                    DulcetPlayerQueueArtwork(artwork: track.artwork, size: Self.compactArtworkSize)
                        .overlay(alignment: .top) {
                            if let together {
                                DulcetDJJoint(together: together)
                                    .offset(y: -DulcetUpNextList.rowVerticalInset - DulcetMetrics.queueJointSize / 2)
                                    .transition(.scale(scale: 0.4).combined(with: .opacity))
                            }
                        }
                        .animation(.snappy, value: together)
                    activation
                    if !isEditing {
#if os(iOS)
                        if track.streamed != nil { DulcetStreamedSongRequest(track: track, identifier: moreIdentifier + ".request") }
#endif
#if os(macOS)
                        // A song the server doesn't have ends in its arrow; a right click has the menu.
                        if track.streamed == nil { timeOrMore } else {
                            DulcetStreamedSongRequest(track: track, identifier: moreIdentifier + ".request") { timeOrMore }
                        }
#else
                        // Its menu holds what a tap and a swipe do; a long press still opens it.
                        if track.streamed == nil { more }
#if os(iOS)
                        if isMarked { playButton } else if let reorderHandle { reorderHandle }
#endif
#endif
                    }
                }
            }
#endif
        }
        .padding(.vertical, accessibilityLayout ? DulcetSpacing.xs : Self.compactVerticalPadding)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
#if os(macOS)
        .onHover { hovered = $0 }
        .background {
            if surface != .window {
                RoundedRectangle(cornerRadius: DulcetMetrics.macRowSelectionCornerRadius, style: .continuous)
                    .fill(surface == .selection ? Color.dulcetAccent : Color.dulcetUnfocusedSelection)
                    .padding(-DulcetSpacing.xxs)
            }
        }
#else
#if os(iOS)
        .dulcetQueueMarkSurface(isMarked)
#endif
        // The Mac's list opens the menu, for every row chosen in it.
        .contextMenu { actions }
#endif
#if !os(tvOS)
        .dulcetSongShareHost()
#endif
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(activationIdentifier + ".container")
    }

#if os(macOS)
    func standing(on surface: DulcetTrackRowSurface) -> Self {
        var row = self
        row.surface = surface
        return row
    }
#endif

#if os(iOS)
    private var isMarked: Bool { !isEditing && mark?.isOn(entryID) == true }

    private var playButton: some View {
        DulcetQueuePlayButton(title: track.title, identifier: activationIdentifier + ".play") {
            mark?.clear()
            onActivate()
        }
    }
#endif

    private var moreIsShown: Bool { hovered || menuFocused }

#if os(macOS)
    /// The time holds the row's trailing edge; More takes its place on hover, so a row at rest
    /// doesn't keep an empty column beyond the time.
    private var timeOrMore: some View {
        ZStack(alignment: .trailing) {
            Text(track.duration.dulcetDuration).font(.caption.monospacedDigit()).dulcetForeground(primaryPair)
                .opacity(moreIsShown ? 0 : 1)
            more
        }
    }
#endif

    /// A phone's queue is read down a long list, as the system player's Playing Next is: a row is
    /// its title and artist on one line each beside a small cover, about 56 points, so a 14-song
    /// queue shows seven rows where it showed four and a half (OBSERVED on iPhone, 2026-11-28: three
    /// lines and a 48-point cover made a 90-point row). The Mac's narrow column beside the page reads
    /// the same way. The album is spoken, not shown. On Apple TV, and at accessibility sizes, the row
    /// keeps every line.
#if os(iOS) || os(macOS)
    static var isCompact: Bool { true }
    static var compactArtworkSize: CGFloat { 40 }
    static var compactVerticalPadding: CGFloat { 0 }
#else
    static var isCompact: Bool { false }
    static var compactArtworkSize: CGFloat { 48 }
    static var compactVerticalPadding: CGFloat { 0 }
#endif

    private var compact: Bool { Self.isCompact && !accessibilityLayout }

    private var albumLine: String? {
        guard let album = track.albumTitle, album != sourceDisplayName else { return nil }
        return album
    }

    private var primaryPair: DulcetRegisteredContrastPair {
#if os(macOS)
        surface.primaryPair
#else
        .primaryTextOnWindow
#endif
    }

    /// On the Mac a click chooses the row and a double click plays it, which is the list's to see.
    @ViewBuilder private var activation: some View {
#if os(macOS)
        words
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(surface == .window ? .isButton : [.isButton, .isSelected])
            .accessibilityAction { onActivate() }
            .accessibilityHint(DulcetStrings.play)
            .accessibilityValue(compact ? albumLine ?? String() : String())
            .accessibilityIdentifier(activationIdentifier)
#elseif os(iOS)
        Button {
            if let mark, let entryID { mark.tap(entryID) } else { onActivate() }
        } label: { words }
            .buttonStyle(.plain)
            .accessibilityValue(spokenDetails)
            // VoiceOver's double tap is meant, and the row was read out before it.
            .accessibilityAction { onActivate() }
            .accessibilityIdentifier(activationIdentifier)
#else
        Button(action: onActivate) { words }
            .buttonStyle(.plain)
            .accessibilityIdentifier(activationIdentifier)
#endif
    }

    private var words: some View {
        VStack(alignment: .leading, spacing: compact ? 1 : 4) {
            Text(track.title)
                .font(compact ? .body : .headline)
                .lineLimit(accessibilityLayout ? nil : (compact ? 1 : 2))
                .fixedSize(horizontal: false, vertical: true)
            Text(DulcetStrings.artistNames(track.artistNames))
                .font(.subheadline)
                .dulcetForeground(primaryPair)
                .lineLimit(accessibilityLayout ? nil : 1)
            if !compact, let album = albumLine {
                Text(album)
                    .font(.caption)
                    .dulcetForeground(primaryPair)
                    .lineLimit(accessibilityLayout ? nil : 1)
            }
        }
#if os(macOS)
        .dulcetForeground(primaryPair)
#endif
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
    }

#if os(iOS)
    private var spokenDetails: String {
        [compact ? albumLine : nil, track.duration.map { $0.dulcetDuration }]
            .compactMap { $0 }.joined(separator: ", ")
    }
#endif

    private var more: some View {
        Menu { actions } label: {
            Image(systemName: "ellipsis")
                .font(.body.weight(.semibold))
#if os(macOS)
                .dulcetForeground(primaryPair)
                .opacity(moreIsShown ? 1 : 0)
#endif
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(Rectangle())
        }
        .menuIndicator(.hidden)
#if os(tvOS)
        // The hero's More is this circle, so the panel has one family of buttons.
        .menuStyle(.button)
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
#else
        .buttonStyle(.plain)
#endif
        .focused($menuFocused)
        .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.more, track.title))
        .accessibilityIdentifier(moreIdentifier)
    }

    @ViewBuilder private var actions: some View {
#if os(macOS)
        menuActions()
#else
        // Leaving the queue first, as on the Mac.
        menuActions()
        songActions
#endif
    }

#if !os(macOS)
    private var songActions: some View {
        DulcetTrackMenuItems(
            track: track.replacingDownloadState(store.downloadState(for: track)),
            onPlay: onActivate, queueAddition: nil, offersAlbum: true, publishedRating: nil,
            onDownload: store.downloadAction(for: track), onNavigate: {}
        )
    }
#endif
}

#if os(iOS)
/// The one row of the queue a touch has marked. The song that plays goes on: only the play button
/// in the marked row changes it, and after a few seconds without it the row is as it was.
@MainActor @Observable
final class DulcetQueueMark {
    private var entry: DulcetQueueEntryID?
    @ObservationIgnored private var end: Task<Void, Never>?

    func isOn(_ id: DulcetQueueEntryID?) -> Bool { id != nil && id == entry }

    func tap(_ id: DulcetQueueEntryID) {
        guard id != entry else { return clear() }
        set(id)
        end = Task { [weak self] in
            try? await Task.sleep(for: .seconds(6))
            if !Task.isCancelled { self?.clear() }
        }
    }

    func clear() { set(nil) }

    private func set(_ id: DulcetQueueEntryID?) {
        end?.cancel()
        withAnimation(UIAccessibility.isReduceMotionEnabled ? nil : .snappy(duration: 0.2)) { entry = id }
    }
}

/// Stands where the marked row's handle was, so nothing else in the row moves.
struct DulcetQueuePlayButton: View {
    let title: String
    let identifier: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: "play.circle.fill")
                .font(.title)
                .dulcetForeground(.primaryTextOnWindow)
                .frame(minWidth: DulcetMetrics.minimumTouchTarget, minHeight: DulcetMetrics.minimumTouchTarget)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .transition(.opacity)
        .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.play, title))
        .accessibilityIdentifier(identifier)
    }
}

extension View {
    /// What a marked row stands on.
    func dulcetQueueMarkSurface(_ isMarked: Bool) -> some View {
        background {
            if isMarked {
                RoundedRectangle(cornerRadius: DulcetMetrics.liftedRowCornerRadius, style: .continuous)
                    .fill(.quaternary)
                    .padding(.horizontal, -DulcetUpNextList.rowInset / 2)
                    .padding(.vertical, -DulcetSpacing.xxs)
            }
        }
    }
}
#endif

/// Queue covers use the shared fetch/cache pipeline with a neutral loading and failure surface.
struct DulcetPlayerQueueArtwork: View {
    let artwork: DulcetArtwork
    let size: CGFloat

    var body: some View {
        DulcetArtworkView(artwork: artwork, size: size)
    }
}
