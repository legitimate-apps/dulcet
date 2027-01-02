#if os(iOS) || os(macOS)
import LinkPresentation
import SwiftUI

/// Music on its way to the system's share sheet: the link, and what its preview shows. The app has all of it,
/// so the system fetches nothing.
struct DulcetSongShare: Identifiable {
    let id = UUID()
    let link: DulcetSongLink
    /// The cover this device already has.
    let cover: CGImage?
    /// The view the sheet points at on iPad and Mac. It also keeps the sheet in the window it was asked for in.
    let host: Namespace.ID

    var previewTitle: String { DulcetStrings.songShareTitle(link.title, artists: link.owner.map { [$0] } ?? link.artists) }
}

extension DulcetPresentationStore {
    func share(_ track: DulcetTrack, from host: Namespace.ID) {
        guard let link = DulcetSongLink(track) else { return }
        share(link, artwork: track.artwork, from: host)
    }

    func share(_ link: DulcetSongLink, artwork: DulcetArtwork, from host: Namespace.ID) {
        let cover = storedCover(of: artwork)
        // Search results have no song count. Read it only after Share is chosen.
        if let id = link.collectionID, link.songCount == nil, let session = librarySession, session.reader != nil {
            let query: DulcetLibraryQuery = link.kind == .album ? .album(rawID: id) : .playlist(rawID: id)
            session.resolveTracks(of: query) { [weak self] _, window in
                let count = window.header?.songCount ?? (window.itemsState == .present ? window.items.count : nil)
                let full = DulcetSongLink(title: link.title, artists: link.artists, kind: link.kind, collectionID: id,
                                          year: link.year, songCount: count, owner: link.owner, releaseGroupID: link.releaseGroupID)
                self?.songShare = DulcetSongShare(link: full ?? link, cover: cover, host: host)
            }
        } else {
            songShare = DulcetSongShare(link: link, cover: cover, host: host)
        }
    }

    private func storedCover(of artwork: DulcetArtwork) -> CGImage? {
        guard let reference = artwork.remoteReference else { return nil }
        bringStoredArtwork([(reference, .pixels512)], within: .milliseconds(150))
        return cachedArtwork(reference, sizeBucket: .pixels512).flatMap { DulcetStockAlbumImage.isStock($0) ? nil : $0 }
    }
}

struct DulcetShareCollectionMenuItem: View {
    @Environment(DulcetSearchRest.self) private var rest: DulcetSearchRest?
    let item: DulcetReaderItem
    var complete: DulcetDiscoverDestination?
    var count: Int?
    var short = false

    private var link: DulcetSongLink? {
        switch item.kind {
        case .album:
            let group: String?
            if case let .album(id, _, _)? = complete { group = id }
            else { group = rest?.items[item.id.rawID]?.target?.mbid }
            return DulcetSongLink(title: item.displayTitle, artists: item.credits.map(\.name), kind: .album,
                                  collectionID: item.id.rawID, year: item.displayReleaseYear,
                                  songCount: item.songCount ?? count, releaseGroupID: group)
        case .playlist where !item.local && (item.standing.inServerLibrary || item.standing.people > 1):
            return DulcetSongLink(title: item.displayTitle, artists: [], kind: .playlist, collectionID: item.id.rawID,
                                  songCount: item.songCount ?? count, owner: item.makerName)
        default: return nil
        }
    }

    var body: some View {
        DulcetShareMenuItem(link: link, artwork: item.artwork, short: short)
    }
}

struct DulcetShareMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetSongShareHost) private var host
    let link: DulcetSongLink?
    let artwork: DulcetArtwork
    /// The one word under an icon.
    let short: Bool

    init(link: DulcetSongLink?, artwork: DulcetArtwork, short: Bool = false) {
        self.link = link
        self.artwork = artwork
        self.short = short
    }

    init(album: DulcetAlbum) {
        self.init(link: DulcetSongLink(title: album.title, artists: album.albumArtists, kind: .album,
                                      collectionID: album.id.rawID, year: album.year, songCount: album.trackCount),
                  artwork: album.artwork)
    }

    private var label: String {
        switch link?.kind {
        case .album: DulcetStrings.shareAlbum
        case .playlist: DulcetStrings.sharePlaylist
        default: DulcetStrings.shareSong
        }
    }

    var body: some View {
        if let host, let link {
            Button(short ? DulcetStrings.shareShort : label, systemImage: "square.and.arrow.up") {
                store.share(link, artwork: artwork, from: host)
            }
            .accessibilityIdentifier("dulcet.\(link.kind == .song ? "track" : link.kind.rawValue).share")
        }
    }
}

extension EnvironmentValues {
    @Entry var dulcetSongShareHost: Namespace.ID?
}

extension View {
    /// The share sheet of a song menu in this view points at this view, at `area` of it, or, for a list with one
    /// menu for all its rows, at the pointer. Goes around the menu, which reads the name from the environment; a
    /// menu in no such view doesn't offer Share Song. A row at rest gets no view of its own for it.
    func dulcetSongShareHost(area: CGRect? = nil, pointsAtMouse: Bool = false) -> some View {
        modifier(DulcetSongShareHost(area: area, pointsAtMouse: pointsAtMouse))
    }

    /// For menus that stand where no view can, such as the sidebar's tabs: they get `name` in their environment.
    func dulcetSongShareHost(named name: Namespace.ID, area: CGRect, store: DulcetPresentationStore) -> some View {
        background {
            if let share = store.songShare, share.host == name {
                DulcetSongShareAnchor(share: share, area: area, pointsAtMouse: false) { store.songShare = nil }.id(share.id)
            }
        }
    }

#if os(macOS)
    /// Around the main window: Share Song in the menu bar's Song menu opens here.
    public func dulcetMenuBarShareHost(store: DulcetPresentationStore) -> some View {
        modifier(DulcetMenuBarShareHost(store: store))
    }
#endif
}

#if os(macOS)
private struct DulcetMenuBarShareHost: ViewModifier {
    @Namespace private var name
    let store: DulcetPresentationStore

    func body(content: Content) -> some View {
        content
            .background {
                if let share = store.songShare, share.host == name {
                    DulcetSongShareAnchor(share: share, area: nil, pointsAtMouse: true) { store.songShare = nil }.id(share.id)
                }
            }
            .onAppear { store.songSelection.shareHost = name }
    }
}
#endif

private struct DulcetSongShareHost: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Namespace private var name
    let area: CGRect?
    let pointsAtMouse: Bool

    func body(content: Content) -> some View {
        content
            .background {
                if let share = store.songShare, share.host == name {
                    DulcetSongShareAnchor(share: share, area: area, pointsAtMouse: pointsAtMouse) { store.songShare = nil }.id(share.id)
                }
            }
            .environment(\.dulcetSongShareHost, name)
    }
}

#if os(iOS)
private struct DulcetSongShareAnchor: UIViewRepresentable {
    let share: DulcetSongShare
    let area: CGRect?
    /// Only the Mac has lists with one menu for all rows.
    let pointsAtMouse: Bool
    let onEnd: () -> Void

    func makeUIView(context: Context) -> Anchor { Anchor(share: share, area: area, onEnd: onEnd) }
    func updateUIView(_ view: Anchor, context: Context) {}

    final class Anchor: UIView {
        private let share: DulcetSongShare
        private let area: CGRect?
        private let onEnd: () -> Void
        private var hasStarted = false

        init(share: DulcetSongShare, area: CGRect?, onEnd: @escaping () -> Void) {
            self.share = share
            self.area = area
            self.onEnd = onEnd
            super.init(frame: .zero)
            isUserInteractionEnabled = false
        }

        required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard window != nil, !hasStarted else { return }
            hasStarted = true
            Task { await present() }
        }

        private func present() async {
            // What is on its way out, such as the menu, can't present, and nothing can be put over it.
            for _ in 0..<50 {
                guard let presenter else { break }
                if presenter.presentedViewController == nil, !presenter.isBeingPresented {
                    show(over: presenter)
                    return
                }
                try? await Task.sleep(for: .milliseconds(20))
            }
            onEnd()
        }

        private var presenter: UIViewController? {
            var top = window?.rootViewController
            while let next = top?.presentedViewController, !next.isBeingDismissed { top = next }
            return top
        }

        private func show(over presenter: UIViewController) {
            let sheet = UIActivityViewController(activityItems: [DulcetSongShareItem(share)], applicationActivities: nil)
            sheet.completionWithItemsHandler = { [onEnd] _, _, _, _ in onEnd() }
            if let popover = sheet.popoverPresentationController {
                popover.sourceView = self
                popover.sourceRect = area ?? bounds
            }
            presenter.present(sheet, animated: true)
        }
    }
}

/// The link as a link, with the preview the app made for it.
private final class DulcetSongShareItem: NSObject, UIActivityItemSource {
    private let share: DulcetSongShare

    init(_ share: DulcetSongShare) { self.share = share }

    func activityViewControllerPlaceholderItem(_ controller: UIActivityViewController) -> Any { share.link.url }

    func activityViewController(_ controller: UIActivityViewController, itemForActivityType type: UIActivity.ActivityType?) -> Any? {
        share.link.url
    }

    func activityViewController(_ controller: UIActivityViewController, subjectForActivityType type: UIActivity.ActivityType?) -> String {
        share.previewTitle
    }

    func activityViewControllerLinkMetadata(_ controller: UIActivityViewController) -> LPLinkMetadata? {
        let metadata = LPLinkMetadata()
        metadata.originalURL = share.link.url
        metadata.url = share.link.url
        metadata.title = share.previewTitle
        if let cover = share.cover.map({ UIImage(cgImage: $0) }) {
            metadata.imageProvider = NSItemProvider(object: cover)
            metadata.iconProvider = NSItemProvider(object: cover)
        } else if let icon = Self.appIcon {
            metadata.iconProvider = NSItemProvider(object: icon)
        }
        return metadata
    }

    private static var appIcon: UIImage? {
        let icons = Bundle.main.object(forInfoDictionaryKey: "CFBundleIcons") as? [String: Any]
        let primary = icons?["CFBundlePrimaryIcon"] as? [String: Any]
        return (primary?["CFBundleIconFiles"] as? [String])?.last.flatMap { UIImage(named: $0) }
    }
}
#else
private struct DulcetSongShareAnchor: NSViewRepresentable {
    let share: DulcetSongShare
    let area: CGRect?
    let pointsAtMouse: Bool
    let onEnd: () -> Void

    func makeNSView(context: Context) -> Anchor { Anchor(share: share, area: area, pointsAtMouse: pointsAtMouse, onEnd: onEnd) }
    func updateNSView(_ view: Anchor, context: Context) {}

    final class Anchor: NSView, NSSharingServicePickerDelegate {
        private let share: DulcetSongShare
        private let area: CGRect?
        private let pointsAtMouse: Bool
        private let onEnd: () -> Void
        private var picker: NSSharingServicePicker?

        init(share: DulcetSongShare, area: CGRect?, pointsAtMouse: Bool, onEnd: @escaping () -> Void) {
            self.share = share
            self.area = area
            self.pointsAtMouse = pointsAtMouse
            self.onEnd = onEnd
            super.init(frame: .zero)
        }

        required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

        /// `area` is measured from the top, as SwiftUI does.
        override var isFlipped: Bool { true }
        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            guard window != nil, picker == nil else { return }
            let cover = share.cover.map { NSImage(cgImage: $0, size: .zero) } ?? NSApp.applicationIconImage
            let picker = NSSharingServicePicker(items: [NSPreviewRepresentingActivityItem(
                item: share.link.url as NSURL, title: share.previewTitle,
                image: cover, icon: cover)])
            picker.delegate = self
            self.picker = picker
            // In the next turn: the view has its size then, and the menu is gone.
            Task { [weak self] in self?.show() }
        }

        private func show() {
            guard let window, let picker else { return onEnd() }
            var place = area ?? bounds
            if pointsAtMouse {
                let mouse = convert(window.mouseLocationOutsideOfEventStream, from: nil)
                place = CGRect(x: min(max(mouse.x, bounds.minX), bounds.maxX), y: min(max(mouse.y, bounds.minY), bounds.maxY),
                               width: 1, height: 1)
            }
            picker.show(relativeTo: place, of: self, preferredEdge: .maxY)
        }

        nonisolated func sharingServicePicker(_ picker: NSSharingServicePicker, didChoose service: NSSharingService?) {
            MainActor.assumeIsolated { onEnd() }
        }
    }
}
#endif
#endif
