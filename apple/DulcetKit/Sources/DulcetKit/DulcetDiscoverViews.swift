#if os(iOS) || os(macOS)
import SwiftUI

public struct DulcetDiscoverSearchView: View {
    @Environment(\.dulcetShellSearchField) private var shellSearchField
    @State private var model: DulcetDiscoverModel
    /// The store's query, which outlives these views.
    @Binding private var query: String
    private let openLibrary: (DulcetDiscoverLibraryRef) -> Void
    /// Opens a result in the store's Search path, as every other page opens: Back, the player bar and, on
    /// the Mac, Command-[ and the sidebar's Search row work there, and a window that changes width keeps it.
    private let openMetadata: (DulcetDiscoverDestination) -> Void
    public init(reader: any DulcetDiscoverReading, openLibrary: @escaping (DulcetDiscoverLibraryRef) -> Void,
                openMetadata: @escaping (DulcetDiscoverDestination) -> Void, query: Binding<String>) {
        _query = query; self.openMetadata = openMetadata
        _model = State(initialValue: DulcetDiscoverModel(reader: reader)); self.openLibrary = openLibrary
    }
    public var body: some View {
        results
        .dulcetDiscoverConnection(model.publication.map(status) ?? .init(age: nil, error: nil, connection: "online")) {
            model.reader.setQuery(query)
        }
        .dulcetForeground(.primaryTextOnWindow)
        .onChange(of: query) { _, query in model.reader.setQuery(query) }
        .onAppear { model.open(); model.reader.setQuery(query) }
        // A page opened from these results covers them. Keep the answer for the way back.
        .onDisappear { model.close() }
#if os(macOS)
        // No large title on iPhone and iPad: its space would stay empty above the scopes while the field
        // is in use.
        .dulcetNavigationTitle(DulcetStrings.search)
#endif
    }
    private func status(_ publication: DulcetDiscoverPublication) -> DulcetDiscoverStatus {
        let statuses = publication.groups.map {
            DulcetDiscoverStatus(age: $0.page?.age, error: $0.error, connection: publication.connection)
        }
        return statuses.first(where: \.serverReadFailed)
            ?? statuses.first(where: { $0.error?.code == "rate-limited" })
            ?? statuses.first(where: { $0.notice != nil || $0.ageText != nil })
            ?? DulcetDiscoverStatus(age: nil, error: nil, connection: publication.connection)
    }
    private var results: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if !shellSearchField {
            TextField(DulcetStrings.discoverSearchPrompt, text: $query)
                .textFieldStyle(.roundedBorder)
                .accessibilityIdentifier("discover.query")
            }
            Text(DulcetStrings.discoverCredit).font(.caption).dulcetForeground(.secondaryTextOnWindow)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: DulcetSpacing.md) {
                    if let publication = model.publication {
                        DulcetDiscoverStatusView(status: status(publication)) { model.reader.setQuery(query) }
                        ForEach(publication.groups, id: \.kind) { group in
                            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                                Text(groupTitle(group.kind)).font(.title2.weight(.semibold)).accessibilityAddTraits(.isHeader)
                                    .accessibilityIdentifier("discover.group.\(group.kind)")
                                if let page = group.page {
                                    ForEach(page.items, id: \.id) { item in
                                        metadataLink(item)
                                        .buttonStyle(.plain)
                                        .accessibilityIdentifier("discover.item.\(item.id)")
                                        .accessibilityLabel(DulcetStrings.readerRowAccessibility(item.title, DulcetDiscoverItemPresentation(item: item).availabilityText))
                                    }
                                    if page.nextCursor != nil {
                                        Button(DulcetStrings.libraryLoadMore) { model.reader.loadMore(kind: group.kind) }
                                            .disabled(group.loading).accessibilityIdentifier("discover.more.\(group.kind)")
                                    }
                                }
                                if group.loading { ProgressView().accessibilityLabel(DulcetStrings.loadingMore) }
                            }
                        }
                        if !query.isEmpty, !publication.groups.isEmpty, publication.query == query.trimmingCharacters(in: .whitespacesAndNewlines), publication.groups.allSatisfy({ !$0.loading && $0.error == nil && $0.page != nil && $0.page?.items.isEmpty == true }) {
                            Text(DulcetStrings.discoverNoResults).dulcetForeground(.secondaryTextOnWindow)
                        }
                    } else { ProgressView() }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
#if os(iOS)
            .scrollDismissesKeyboard(.interactively)
#endif
        }
        .padding(DulcetSpacing.md)
    }
    private func metadataLink(_ item: DulcetDiscoverItem) -> some View {
        Button { openMetadata(DulcetDiscoverDestination(item: item)) } label: {
            DulcetDiscoverItemRow(item: item, reader: model.reader)
        }
    }

    private func groupTitle(_ kind: String) -> String {
        switch kind { case "artist": DulcetStrings.artists; case "album": DulcetStrings.albums; case "song": DulcetStrings.myLibrarySongs; default: kind }
    }
}

struct DulcetDiscoverItemRow: View {
    let item: DulcetDiscoverItem
    let reader: any DulcetDiscoverReading
    /// Shelf rows say "In your library" for what is held and nothing for what is not; a search
    /// result says every state, because there it is the answer to the question asked.
    var quietAvailability = false
    private var availability: String? {
        let text = DulcetDiscoverItemPresentation(item: item).availabilityText
        guard quietAvailability else { return text }
        return ["held", "partlyHeld"].contains(item.availability.status) ? text : nil
    }
    var body: some View {
        HStack(spacing: DulcetSpacing.sm) {
            DulcetDiscoverArtworkView(reader: reader, artworkId: item.artworkId,
                                      shape: item.kind == "artist" ? .circle : .rounded, title: item.title)
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(verbatim: item.title).font(.headline).dulcetForeground(.primaryTextOnWindow)
                if let artist = item.artist { Text(verbatim: artist).font(.subheadline).dulcetForeground(.secondaryTextOnWindow) }
                if let availability { Text(availability).font(.caption).dulcetForeground(.secondaryTextOnWindow) }
            }
            Spacer(minLength: 0)
            Image(systemName: "chevron.right").font(.caption).dulcetForeground(.secondaryTextOnWindow).accessibilityHidden(true)
        }
        .padding(.vertical, DulcetSpacing.xs).contentShape(Rectangle())
    }
}

struct DulcetDiscoverStatusView: View {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    let status: DulcetDiscoverStatus
    var prefix = "discover"
    var retry: () -> Void
    @State private var clock = Date.distantPast

    private var current: DulcetDiscoverStatus {
        .init(age: status.age, error: status.error, connection: status.connection, now: max(clock, status.now))
    }

    var body: some View {
        // The connection has its line at the page's foot (`dulcetDiscoverConnection`).
        if store?.readerConnectionIndicator(serverReadFailed: status.serverReadFailed) != nil {
            EmptyView()
        } else if current.showsRefreshStatus(isSettlingConnection: store?.librarySession?.isSettlingConnection == true) {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                if let notice = current.notice {
                    Text(notice).font(.callout).accessibilityIdentifier(prefix + ".error")
                } else if let age = current.ageText {
                    DulcetConnectionStatus(indicator: nil, identifier: prefix + ".age", retry: retry, freshness: age)
                }
                if status.error?.retryable == true {
                    Button(DulcetStrings.readerTryAgain, action: retry)
                        .disabled(!current.canRetry).accessibilityIdentifier(prefix + ".retry")
                }
            }
            .dulcetForeground(.secondaryTextOnWindow)
            .fixedSize(horizontal: false, vertical: true)
            .task(id: status.error?.retryAt) {
                guard let deadline = status.error?.retryAt else { return }
                // Wake only at the server deadline. No animation/polling keeps native input idle.
                try? await Task.sleep(for: .seconds(max(0, deadline.timeIntervalSinceNow)))
                if !Task.isCancelled { clock = .now }
            }
        }
    }
}

private struct DulcetDiscoverConnectionLine: View {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    let status: DulcetDiscoverStatus
    let prefix: String
    let retry: () -> Void

    var body: some View {
        if let store {
            DulcetConnectionStatus(indicator: store.readerConnectionIndicator(serverReadFailed: status.serverReadFailed),
                identifier: prefix + ".connection", retryIdentifier: prefix + ".retry", retry: {
                    if store.readerConnectionIndicator() != nil {
                        dulcetReaderRetry(store)
                    } else { retry() }
                }, accountBannerStyle: .page)
        }
    }
}

extension View {
    func dulcetDiscoverConnection(_ status: DulcetDiscoverStatus, prefix: String = "discover",
                                  retry: @escaping () -> Void) -> some View {
        dulcetPageStatus { DulcetDiscoverConnectionLine(status: status, prefix: prefix, retry: retry) }
    }
}

struct DulcetDiscoverDetailView: View {
    @State private var model: DulcetDiscoverModel
    @State private var detail: DulcetDiscoverDetailModel
    @Environment(\.openURL) private var openURL
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var presentationStore: DulcetPresentationStore?
#if os(macOS)
    @State private var pageWidth: CGFloat = 0
#endif
    let destination: DulcetDiscoverDestination
    let openLibrary: (DulcetDiscoverLibraryRef) -> Void
    let openMetadata: (DulcetDiscoverDestination) -> Void
    let wishSourceOverride: DulcetWishSource?
    init(reader: any DulcetDiscoverReading, destination: DulcetDiscoverDestination, openLibrary: @escaping (DulcetDiscoverLibraryRef) -> Void, openMetadata: @escaping (DulcetDiscoverDestination) -> Void, wishSourceOverride: DulcetWishSource? = nil) {
        _model = State(initialValue: DulcetDiscoverModel(reader: reader))
        _detail = State(initialValue: DulcetDiscoverDetailModel(reader: reader))
        self.destination = destination; self.openLibrary = openLibrary; self.openMetadata = openMetadata; self.wishSourceOverride = wishSourceOverride
    }
    private var item: DulcetDiscoverItem? {
        switch destination { case .artist: detail.artist?.item; case .album: detail.album?.item; case let .item(item, _): item }
    }
    private var status: DulcetDiscoverStatus {
        .init(age: detail.artist?.albums.age ?? detail.album?.tracks.age, error: detail.error,
              connection: model.publication?.connection ?? "online")
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                DulcetDiscoverStatusView(status: status) { detail.load(destination) }
                if let item {
#if os(macOS)
                    header(item)
#else
                    DulcetDiscoverArtworkView(reader: model.reader, artworkId: item.artworkId, size: 160, title: item.title)
                    Text(verbatim: item.title).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier(titleIdentifier(item))
                    if let artist = item.artist { Text(verbatim: artist).font(.title3).dulcetForeground(.secondaryTextOnWindow) }
                    if let year = year(of: item) { Text(year).font(.subheadline).dulcetForeground(.secondaryTextOnWindow) }
                    Text(DulcetDiscoverItemPresentation(item: item).availabilityText).font(.callout)
                    wishActions(item)
#endif
                    if let error = model.mutationError, error.code != "cancelled" { Text(DulcetStrings.discoverNotSaved).accessibilityIdentifier("discover.save-error") }
                    ForEach(safeLinks(item.links), id: \.url) { link in
                        Button(DulcetStrings.discoverOpenLink(link.relation)) { if let url = URL(string: link.url) { openURL(url) } }
                    }
                }
                if let artist = detail.artist {
                    ForEach(artist.albums.items, id: \.id) { album in detailLink(album) }
                    if artist.albums.nextCursor != nil, case let .artist(mbid) = destination {
                        Button(DulcetStrings.libraryLoadMore) { detail.loadMoreArtist(mbid) }.disabled(detail.loading)
                    }
                }
                if let album = detail.album {
                    if !album.editions.isEmpty {
                        editionControl(album)
                            .accessibilityIdentifier("discover.edition")
                            .accessibilityValue(editionTitle(album, releaseId: album.selectedReleaseId))
                    }
                    if detail.requestedReleaseId == nil || album.selectedReleaseId == detail.requestedReleaseId {
                        ForEach(album.tracks.items, id: \.id) { track in detailLink(track) }
                        if album.tracks.nextCursor != nil, case let .album(mbid, _) = destination {
                            Button(DulcetStrings.libraryLoadMore) { detail.loadMoreTracks(mbid) }.disabled(detail.loading)
                        }
                    }
                }
                if detail.loading { ProgressView() }
                Text(DulcetStrings.discoverCredit).font(.caption).dulcetForeground(.secondaryTextOnWindow)
            }
#if os(macOS)
            .padding(.horizontal, DulcetMetrics.contentMargin(forWidth: pageWidth) - DulcetSpacing.md)
#endif
            .padding(DulcetSpacing.md).frame(maxWidth: .infinity, alignment: .leading)
        }
        .dulcetDiscoverConnection(status) { detail.load(destination) }
        .dulcetForeground(.primaryTextOnWindow)
#if os(macOS)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { pageWidth = $0 }
        // The page shows its name itself; the window's menu entry and VoiceOver need it too.
        .dulcetDetailNavigationTitle(item?.title ?? "", visible: false)
#endif
        .onChange(of: presentationStore?.showsNowPlayingBar, initial: true) { _, required in
            DulcetUIProofMarkers.record("discover-player-bar-required:\(required == true)")
        }
        .onAppear { model.open(); detail.load(destination) }
        .onChange(of: presentationStore?.librarySession?.isOnline) { _, online in
            if online == true, detail.error?.code == "offline" { detail.load(destination) }
        }
        .onDisappear { model.close(); detail.close() }
    }

    private func titleIdentifier(_ item: DulcetDiscoverItem) -> String {
        item.kind == "artist" ? "discover.artist.title" : "discover.album.title"
    }

    private func year(of item: DulcetDiscoverItem) -> String? {
        DulcetReleaseDatePresentation.year(item.year, originalReleaseDate: item.releaseDate)?.formatted(.number.grouping(.never))
    }

    private func wishActions(_ item: DulcetDiscoverItem) -> some View {
        DulcetDiscoverWishActions(model: model, item: item, source: wishSource(item), openLibrary: openLibrary)
            .disabled(detail.loading)
    }

#if os(macOS)
    /// The same header as the library's album and artist pages.
    private func header(_ item: DulcetDiscoverItem) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(pageWidth, accessibilitySize: accessibilitySize)
        return DulcetDetailHeader(
            title: item.title,
            titleIdentifier: titleIdentifier(item),
            metadata: year(of: item),
            arrangement: arrangement,
            artworkSize: arrangement.artworkSize(width: pageWidth, accessibilitySize: accessibilitySize)
        ) { size in
            DulcetDiscoverArtworkView(reader: model.reader, artworkId: item.artworkId, size: size,
                                      shape: item.kind == "artist" ? .circle : .rounded, title: item.title)
        } credit: {
            if let artist = item.artist { Text(verbatim: artist).font(.title3).dulcetForeground(.secondaryTextOnWindow) }
        } accessory: {
            Text(DulcetDiscoverItemPresentation(item: item).availabilityText).font(.callout)
        } actions: {
            wishActions(item)
        }
    }
#endif

    @ViewBuilder
    private func editionControl(_ album: DulcetDiscoverAlbum) -> some View {
#if os(iOS)
        if dynamicTypeSize.isAccessibilitySize {
            // The system menu picker's fixed-height label clips wrapped accessibility text.
            // Keep its selection semantics in the menu and let the visible label grow vertically.
            Menu {
                editionPicker(album).pickerStyle(.inline)
            } label: {
                HStack(alignment: .firstTextBaseline) {
                    Text(editionTitle(album, releaseId: detail.requestedReleaseId ?? album.selectedReleaseId))
                        .fixedSize(horizontal: false, vertical: true)
                    Image(systemName: "chevron.up.chevron.down")
                        .accessibilityHidden(true)
                }
                .frame(minHeight: 44, alignment: .leading)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(DulcetStrings.discoverEdition)
        } else {
            editionPicker(album)
        }
#else
        editionPicker(album)
#endif
    }

    private func editionTitle(_ album: DulcetDiscoverAlbum, releaseId: String?) -> String {
        guard let edition = album.editions.first(where: { $0.releaseId == releaseId }) else {
            return DulcetStrings.discoverUnknownDate
        }
        return DulcetStrings.discoverEditionTitle(DulcetReleaseDatePresentation.text(edition.releaseDate) ?? DulcetStrings.discoverUnknownDate, edition.trackCount)
    }

    private func editionPicker(_ album: DulcetDiscoverAlbum) -> some View {
        Picker(DulcetStrings.discoverEdition, selection: Binding(get: {
            detail.requestedReleaseId ?? album.selectedReleaseId ?? ""
        }, set: { releaseId in
            if case let .album(mbid, _) = destination { detail.loadAlbum(mbid, releaseId: releaseId) }
        })) {
            ForEach(album.editions, id: \.releaseId) { edition in
                Text(DulcetStrings.discoverEditionTitle(DulcetReleaseDatePresentation.text(edition.releaseDate) ?? DulcetStrings.discoverUnknownDate, edition.trackCount)).tag(edition.releaseId)
            }
        }
    }

    private var sourceType: String {
        switch destination { case .artist: "artist"; case .album: "album"; case let .item(_, source): source.type }
    }
    private func wishSource(_ item: DulcetDiscoverItem) -> DulcetWishSource {
        if let wishSourceOverride { return wishSourceOverride }
        if case let .item(_, source) = destination { return source }
        return .init(type: sourceType, id: item.id)
    }
    private func safeLinks(_ links: [DulcetDiscoverLink]) -> [DulcetDiscoverLink] {
        links.filter { URL(string: $0.url).map { $0.scheme?.lowercased() == "https" && $0.host != nil && $0.user == nil && $0.password == nil } ?? false }
    }
    private func detailLink(_ item: DulcetDiscoverItem) -> some View {
        let destination = DulcetDiscoverDestination(item: item, source: .init(type: sourceType, id: self.item?.id))
        return Button { openMetadata(destination) } label: { DulcetDiscoverItemRow(item: item, reader: model.reader) }
        .buttonStyle(.plain).accessibilityIdentifier("discover.item.\(item.id)")
        .accessibilityLabel(DulcetStrings.readerRowAccessibility(item.title, DulcetDiscoverItemPresentation(item: item).availabilityText))
    }
}

struct DulcetDiscoverWishActions: View {
    let model: DulcetDiscoverModel
    let item: DulcetDiscoverItem
    let source: DulcetWishSource
    let openLibrary: (DulcetDiscoverLibraryRef) -> Void
    var body: some View {
        let row = model.row(for: item)
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if let row {
                if row.pending { Text(DulcetStrings.discoverWaiting).accessibilityIdentifier("wishlist.pending") }
                Button(DulcetStrings.discoverRemoveWish, systemImage: "bookmark.slash") { model.remove(row.key) }
                    .dulcetDimsWhenDisabled()
                    .disabled(model.publication?.access.canRemoveWish != true)
                    .accessibilityIdentifier("discover.wish")
            } else if DulcetDiscoverItemPresentation(item: item).canWish && model.publication?.access.canAddWish == true {
                Button(DulcetStrings.discoverAddWish, systemImage: "bookmark") { model.add(item, source: source) }
                    .dulcetDimsWhenDisabled()
                    .accessibilityIdentifier("discover.wish")
            }
            ForEach(Array(DulcetDiscoverItemPresentation(item: item).libraryReferences.enumerated()), id: \.offset) { _, ref in
                let actionTitle = ref.type == "song" ? DulcetStrings.play : DulcetStrings.discoverOpenLibrary
                Button(actionTitle) { openLibrary(ref) }
                    .accessibilityIdentifier("discover.openLibrary")
                if model.publication?.access.canRejectMatch == true {
                    Button(DulcetStrings.discoverReject) { model.reject(item, ref: ref, wishId: row?.wish?.id) }.accessibilityIdentifier("discover.reject")
                }
            }
        }
    }
}

/// Decoded Discover covers for this run of the app, so a tile that scrolls back or a shelf visited a
/// second time paints its first frame with the cover already there. The server's cover ids name
/// immutable images, and the core keeps the bytes on the device across launches.
@MainActor
enum DulcetDiscoverImageMemory {
#if os(iOS)
    typealias Platform = UIImage
#else
    typealias Platform = NSImage
#endif
    private static let cache: NSCache<NSString, Platform> = {
        let cache = NSCache<NSString, Platform>(); cache.countLimit = 200
        cache.totalCostLimit = 48 * 1024 * 1024
        return cache
    }()
    static func image(for artworkId: String) -> Platform? { cache.object(forKey: artworkId as NSString) }
    @discardableResult static func store(_ data: Data, for artworkId: String) -> Platform? {
        guard let image = Platform(data: data) else { return nil }
        let pixels = image.representationPixelCount
        cache.setObject(image, forKey: artworkId as NSString, cost: data.count + pixels * 4)
        return image
    }
}

private extension DulcetDiscoverImageMemory.Platform {
    /// Pixels once decoded, which is what a held picture costs.
    var representationPixelCount: Int {
#if os(iOS)
        Int(size.width * scale) * Int(size.height * scale)
#else
        representations.map { $0.pixelsWide * $0.pixelsHigh }.max() ?? 0
#endif
    }
}

struct DulcetDiscoverArtworkView: View {
    enum Shape { case rounded, circle }
    let reader: any DulcetDiscoverReading
    let artworkId: String?
    var size: CGFloat = DulcetDiscoverMetrics.rowArtworkSide
    var shape: Shape = .rounded
    /// Names the placeholder: an artist without a cover shows their initial.
    var title = ""
    let refreshedAt: Date?
    @State private var image: DulcetDiscoverImageMemory.Platform?
    @State private var operation: (any DulcetLibraryReaderCancellable)?
    @State private var loadGeneration = 0
    @State private var retryAfterLoad = false

    private struct LoadKey: Equatable {
        let artworkId: String?
        let refreshedAt: Date?
    }
    private var loadKey: LoadKey { LoadKey(artworkId: artworkId, refreshedAt: refreshedAt) }

    init(reader: any DulcetDiscoverReading, artworkId: String?, size: CGFloat = DulcetDiscoverMetrics.rowArtworkSide,
         shape: Shape = .rounded, title: String = "", refreshedAt: Date? = nil) {
        self.reader = reader; self.artworkId = artworkId; self.size = size; self.shape = shape
        self.title = title; self.refreshedAt = refreshedAt
        _image = State(initialValue: artworkId.flatMap { DulcetDiscoverImageMemory.image(for: $0) })
    }
    var body: some View {
        DulcetPictureSquare(size: size) {
            if let image {
#if os(iOS)
                Image(uiImage: image).resizable().scaledToFill()
#else
                Image(nsImage: image).resizable().scaledToFill()
#endif
            } else { placeholder }
        }
        .clipped().clipShape(outline).accessibilityHidden(true)
        .onAppear(perform: load)
        .onChange(of: loadKey) { old, new in
            if old.artworkId != new.artworkId {
                cancelLoad()
                image = new.artworkId.flatMap { DulcetDiscoverImageMemory.image(for: $0) }
                load()
            } else if new.refreshedAt != nil, image == nil {
                // The refreshed page may name the same image that failed on the cached page.
                if operation == nil { load() }
                else { retryAfterLoad = true }
            }
        }
        .onDisappear {
            cancelLoad()
            // A lazy list keeps the rows it has drawn, so a row out of sight holds no picture.
            image = nil
        }
    }
    private var outline: AnyShape {
        shape == .circle ? AnyShape(Circle()) : AnyShape(RoundedRectangle(cornerRadius: DulcetDiscoverMetrics.artworkCornerRadius(forSize: size), style: .continuous))
    }
    private func load() {
        guard image == nil, operation == nil, let artworkId else { return }
        if let held = DulcetDiscoverImageMemory.image(for: artworkId) {
            image = held
            return
        }
        loadGeneration += 1
        let generation = loadGeneration
        var finished = false
        let started = reader.artwork(artworkId: artworkId) { result in
            finished = true
            guard generation == loadGeneration else { return }
            operation = nil
            if case let .success(value) = result { image = DulcetDiscoverImageMemory.store(value, for: artworkId) }
            if retryAfterLoad {
                retryAfterLoad = false
                load()
            }
        }
        if !finished { operation = started }
    }
    private func cancelLoad() {
        loadGeneration += 1
        retryAfterLoad = false
        operation?.cancel()
        operation = nil
    }
    /// The Mac's control background is as white as its page, so the circle takes a grey over it.
    private var placeholderFill: some View {
#if os(macOS)
        Color.dulcetControl.overlay(Color.dulcetSeparator)
#else
        Color.dulcetControl
#endif
    }
    @ViewBuilder private var placeholder: some View {
        if shape == .circle, let initial = title.first(where: { $0.isLetter || $0.isNumber }) {
            placeholderFill.overlay {
                Text(String(initial).uppercased()).font(.system(size: size * 0.42, weight: .semibold, design: .rounded))
                    .dulcetForeground(.secondaryTextOnControl)
            }
        } else {
            DulcetArtworkSurface(artwork: .derived(seed: artworkId ?? title, serverID: "", artworkKey: nil),
                                 size: size, image: nil, role: shape == .circle ? .artist : .cover)
        }
    }
}
#endif
