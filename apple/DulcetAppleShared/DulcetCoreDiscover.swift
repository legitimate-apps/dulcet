import DulcetCore
import DulcetKit
import Foundation

extension DulcetDiscoverTarget {
    init(copy v: AppleDiscoverTarget) {
        self.init(
            kind: v.kind,
            mbid: v.mbid
        )
    }
}

extension DulcetDiscoverLibraryRef {
    init(copy v: AppleDiscoverLibraryRef) {
        self.init(
            providerInstanceId: v.providerInstanceId,
            type: v.type,
            id: v.id
        )
    }
}

extension DulcetDiscoverLink {
    init(copy v: AppleDiscoverLink) {
        self.init(
            relation: v.relation,
            url: v.url
        )
    }
}

extension DulcetDiscoverAge {
    init(copy v: AppleDiscoverAge) {
        self.init(
            fetchedAt: v.fetchedAtMillis.map { Date(timeIntervalSince1970: Double($0.int64Value) / 1000) },
            sourceAgeSeconds: v.sourceAgeSeconds?.int64Value,
            receivedAt: Date(timeIntervalSince1970: Double(v.receivedAtMillis) / 1000),
            stale: v.stale,
            fromDeviceCache: v.fromDeviceCache
        )
    }
}

extension DulcetDiscoverAvailability {
    init(copy v: AppleDiscoverAvailability) {
        self.init(
            status: v.status,
            completeness: v.completeness,
            matchedBy: v.matchedBy,
            matchedTrackCount: v.matchedTrackCount?.intValue,
            totalTrackCount: v.totalTrackCount?.intValue,
            editionReleaseId: v.editionReleaseId,
            libraryItems: (0..<v.libraryItemCount).compactMap { v.libraryItemAt(index: $0) }.map { DulcetDiscoverLibraryRef(copy: $0) }
        )
    }
}

extension DulcetDiscoverItem {
    init(copy v: AppleDiscoverItem) {
        self.init(
            id: v.id,
            kind: v.kind,
            target: v.target.map { DulcetDiscoverTarget(copy: $0) },
            title: v.title,
            artist: v.artist,
            year: v.year?.intValue,
            releaseDate: v.releaseDate,
            artworkId: v.artworkId,
            disc: v.disc?.intValue,
            position: v.position?.intValue,
            duration: v.duration?.intValue,
            listenCount: v.listenCount?.int64Value,
            primaryType: v.primaryType,
            links: (0..<v.linkCount).compactMap { v.linkAt(index: $0) }.map { DulcetDiscoverLink(copy: $0) },
            wishable: v.wishable,
            availability: DulcetDiscoverAvailability(copy: v.availability),
            artistHeld: v.artistHeld,
            artistItem: v.artistItem.map { DulcetDiscoverLibraryRef(copy: $0) },
            artistTarget: v.artistTarget.map { DulcetDiscoverTarget(copy: $0) },
            albumTarget: v.albumTarget.map { DulcetDiscoverTarget(copy: $0) }
        )
    }
}

extension DulcetDiscoverPage {
    init(copy v: AppleDiscoverPage) {
        self.init(
            items: (0..<v.itemCount).compactMap { v.itemAt(index: $0) }.map { DulcetDiscoverItem(copy: $0) },
            nextCursor: v.nextCursor,
            age: DulcetDiscoverAge(copy: v.age)
        )
    }
}

extension DulcetDiscoverEdition {
    init(copy v: AppleDiscoverEdition) {
        self.init(
            releaseId: v.releaseId,
            releaseDate: v.releaseDate,
            trackCount: v.trackCount?.intValue,
            links: (0..<v.linkCount).compactMap { v.linkAt(index: $0) }.map { DulcetDiscoverLink(copy: $0) }
        )
    }
}

extension DulcetDiscoverArtist {
    init(copy v: AppleDiscoverArtist) {
        self.init(
            item: DulcetDiscoverItem(copy: v.item),
            albums: DulcetDiscoverPage(copy: v.albums)
        )
    }
}

extension DulcetDiscoverAlbum {
    init(copy v: AppleDiscoverAlbum) {
        self.init(
            item: DulcetDiscoverItem(copy: v.item),
            editions: (0..<v.editionCount).compactMap { v.editionAt(index: $0) }.map { DulcetDiscoverEdition(copy: $0) },
            selectedReleaseId: v.selectedReleaseId,
            tracks: DulcetDiscoverPage(copy: v.tracks)
        )
    }
}

extension DulcetDiscoverFailure {
    init(copy v: AppleDiscoverFailure) {
        self.init(
            code: v.code,
            retryAt: v.retryAtMillis.map { Date(timeIntervalSince1970: Double($0.int64Value) / 1000) },
            retryable: v.retryable
        )
    }
}

extension DulcetWishSnapshot {
    init(copy v: AppleWishSnapshot) {
        self.init(
            title: v.title,
            artist: v.artist,
            year: v.year?.intValue,
            artworkId: v.artworkId
        )
    }
}

extension DulcetWishSource {
    init(copy v: AppleWishSource) {
        self.init(
            type: v.type,
            id: v.id
        )
    }
}

extension DulcetDiscoverWish {
    init(copy v: AppleDiscoverWish) {
        self.init(
            id: v.id,
            userId: v.userId,
            target: v.target.map { DulcetDiscoverTarget(copy: $0) },
            kind: v.kind,
            snapshot: DulcetWishSnapshot(copy: v.snapshot),
            source: DulcetWishSource(copy: v.source),
            addedAt: Date(timeIntervalSince1970: Double(v.addedAtMillis) / 1000),
            updatedAt: Date(timeIntervalSince1970: Double(v.updatedAtMillis) / 1000),
            state: v.state,
            note: v.note,
            noteAt: v.noteAtMillis.map { Date(timeIntervalSince1970: Double($0.int64Value) / 1000) },
            fulfilledAt: v.fulfilledAtMillis.map { Date(timeIntervalSince1970: Double($0.int64Value) / 1000) },
            libraryItem: v.libraryItem.map { DulcetDiscoverLibraryRef(copy: $0) },
            availability: DulcetDiscoverAvailability(copy: v.availability),
            revision: v.revision,
            matchedTarget: v.matchedTarget.map { DulcetDiscoverTarget(copy: $0) }
        )
    }
}

extension DulcetWishFilter {
    init(copy v: AppleWishFilter) {
        self.init(
            kind: v.kind,
            state: v.state,
            includeFulfilledHistory: v.includeFulfilledHistory
        )
    }
}

extension DulcetDiscoverFeatureAccess {
    init(copy v: AppleDiscoverFeatureAccess) {
        self.init(
            detection: v.detection,
            error: v.error.map { DulcetDiscoverFailure(copy: $0) },
            discoverAvailable: v.discoverAvailable,
            wishlistAvailable: v.wishlistAvailable,
            canSearch: v.canSearch,
            canReadWishlist: v.canReadWishlist,
            canAddWish: v.canAddWish,
            canRemoveWish: v.canRemoveWish,
            canRejectMatch: v.canRejectMatch,
            requestsAvailable: v.requestsAvailable
        )
    }
}

extension DulcetDiscoverGroup {
    init(copy v: AppleDiscoverGroup) {
        self.init(
            kind: v.kind,
            page: v.page.map { DulcetDiscoverPage(copy: $0) },
            loading: v.loading,
            error: v.error.map { DulcetDiscoverFailure(copy: $0) }
        )
    }
}

extension DulcetPendingWishAdd {
    init(copy v: ApplePendingWishAdd) {
        self.init(
            operationId: v.operationId,
            actionTime: Date(timeIntervalSince1970: Double(v.actionTimeMillis) / 1000),
            target: DulcetDiscoverTarget(copy: v.target),
            snapshot: DulcetWishSnapshot(copy: v.snapshot),
            source: DulcetWishSource(copy: v.source)
        )
    }
}

extension DulcetWishRow {
    init(copy v: AppleWishRow) {
        self.init(
            key: v.key,
            wish: v.wish.map { DulcetDiscoverWish(copy: $0) },
            pendingAdd: v.pendingAdd.map { DulcetPendingWishAdd(copy: $0) },
            pending: v.pending,
            error: v.error.map { DulcetDiscoverFailure(copy: $0) }
        )
    }
}

extension DulcetDiscoverPublication {
    init(copy v: AppleDiscoverPublication) {
        self.init(
            providerInstanceId: v.providerInstanceId,
            generation: v.generation,
            access: DulcetDiscoverFeatureAccess(copy: v.access),
            connection: v.connection,
            query: v.query,
            groups: (0..<v.groupCount).compactMap { v.groupAt(index: $0) }.map { DulcetDiscoverGroup(copy: $0) },
            wishes: (0..<v.wishCount).compactMap { v.wishAt(index: $0) }.map { DulcetWishRow(copy: $0) },
            wishlistLoading: v.wishlistLoading,
            wishlistError: v.wishlistError.map { DulcetDiscoverFailure(copy: $0) },
            wishlistSettled: v.wishlistSettled,
            pendingChangeCount: v.pendingChangeCount?.int64Value,
            home: v.home.map { DulcetDiscoverHome(copy: $0) }
        )
    }
}

extension DulcetWishEnqueued {
    init(copy v: AppleWishEnqueued) {
        self.init(
            operationId: v.operationId,
            rowKey: v.rowKey
        )
    }
}

extension DulcetCoreLibraryReader: DulcetDiscoverProviding {
    func openDiscover() -> any DulcetDiscoverReading {
        if let discoverAdapter { return discoverAdapter }
        let adapter = DulcetCoreDiscover(reader: client, artworkFetchGate: artworkFetchGate)
        discoverAdapter = adapter
        return adapter
    }
}

@MainActor final class DulcetCoreDiscover: DulcetDiscoverReading, DulcetDiscoverLibraryMetadataProviding {
    /// Its place behind the song that plays, like every other cover's.
    @MainActor private final class CoverRequest {
        var place: (any DulcetArtworkFetchOperation)?
        var operation: AppleLibraryReaderOperation?
        var isOver = false
        func end() { isOver = true; operation = nil; place?.cancel() }
    }
    private let client: AppleDiscoverClient
    private let lifetime = DulcetDiscoverLifetime()
    private var closed = false
    // Core item constructors are private. Only the bridge retains core command arguments;
    // equality with the copied value prevents substituting an unrelated or modified payload.
    private var items: [DulcetDiscoverItem: AppleDiscoverItem] = [:]
    func title(for reference: DulcetDiscoverLibraryRef) -> String? {
        items.keys.first { $0.availability.libraryItems.contains(reference) }?.title
    }
    func item(for target: DulcetDiscoverTarget) -> DulcetDiscoverItem? { items.keys.first { $0.target == target } }
    private let artworkFetchGate: DulcetArtworkFetchGate?
    init(reader: AppleLibraryReaderClient, artworkFetchGate: DulcetArtworkFetchGate? = nil) {
        client = AppleDiscoverClient(reader: reader)
        self.artworkFetchGate = artworkFetchGate
    }
    /// `DulcetDiscoverItem.song(isrc:title:artist:)` was made here, so the core has never named it.
    private func song(_ item: DulcetDiscoverItem) -> AppleDiscoverItem? {
        guard item.kind == "song", item.id.hasPrefix("isrc:"), item.target?.mbid == item.id else { return nil }
        return client.song(isrc: String(item.id.dropFirst(5)), title: item.title, artist: item.artist)
    }
    private func remember(_ item: AppleDiscoverItem) { items[DulcetDiscoverItem(copy: item)] = item }
    private func remember(_ page: AppleDiscoverPage) {
        for index in 0..<page.itemCount { if let item = page.itemAt(index: index) { remember(item) } }
    }
    func observe(_ listener: @escaping @MainActor (DulcetDiscoverPublication) -> Void) -> any DulcetLibraryReaderCancellable {
        let bridge = DulcetCoreDiscoverListener { [weak self] delivery in
            let value = delivery.value
            guard let self, !self.closed else { return }
            for index in 0..<value.groupCount { if let page = value.groupAt(index: index)?.page { self.remember(page) } }
            if let home = value.home {
                for index in 0..<home.shelfCount {
                    if let page = home.shelfAt(index: index)?.page {
                        for i in 0..<page.itemCount { if let item = page.itemAt(index: i) { self.remember(item) } }
                    }
                }
            }
            listener(DulcetDiscoverPublication(copy: value))
        }
        let subscription = client.observe(listener: bridge)
        return lifetime.operation { [bridge] in _ = bridge; subscription.close() }
    }
    func detect() { guard !closed else { return }; client.detect() }
    func openHome() { guard !closed else { return }; client.openHome() }
    func closeHome() { guard !closed else { return }; client.closeHome() }
    func refreshHome() { guard !closed else { return }; client.refreshHome() }
    func shelf(id: String, cursor: String?, completion: @escaping @MainActor (Result<DulcetDiscoverShelfPage, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.shelf(id: id, cursor: cursor) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { for i in 0..<value.itemCount { if let item = value.itemAt(index: i) { self.remember(item) } } }
                deliver(self.result(response.value.map { DulcetDiscoverShelfPage(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func playlists(query: String, cursor: String?, completion: @escaping @MainActor (Result<DulcetDiscoverPlaylistList, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.playlists(query: query, cursor: cursor) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }

                deliver(self.result(response.value.map { DulcetDiscoverPlaylistList(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func playlist(mbid: String, cursor: String?, completion: @escaping @MainActor (Result<DulcetDiscoverPlaylist, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.playlist(mbid: mbid, cursor: cursor) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { for i in 0..<value.entryCount { if let entry = value.entryAt(index: i) { self.remember(entry.item) } } }
                deliver(self.result(response.value.map { DulcetDiscoverPlaylist(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func setQuery(_ query: String) { guard !closed else { return }; client.setQuery(query: query) }
    func loadMore(kind: String) { guard !closed else { return }; client.loadMore(kind: kind) }
    private var wishlistPages = 0
    func openWishlist() {
        guard !closed else { return }
        wishlistPages += 1
    }
    func refreshWishlist(_ filter: DulcetWishFilter) {
        guard !closed else { return }
        client.refreshWishlist(filter: AppleWishFilter(kind: filter.kind, state: filter.state, includeFulfilledHistory: filter.includeFulfilledHistory))
    }
    func closeWishlist() {
        guard !closed, wishlistPages > 0 else { return }
        wishlistPages -= 1
        if wishlistPages == 0 { client.closeWishlist() }
    }
    private func result<T>(_ value: T?, _ error: AppleDiscoverFailure?) -> Result<T, DulcetDiscoverFailure> {
        if let value { return .success(value) }
        return .failure(error.map(DulcetDiscoverFailure.init(copy:)) ?? .init(code: "invalid-response"))
    }
    func artist(mbid: String, completion: @escaping @MainActor (Result<DulcetDiscoverArtist, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.artist(mbid: mbid) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { self.remember(value.item); self.remember(value.albums) }
                deliver(self.result(response.value.map { DulcetDiscoverArtist(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func artistAlbums(mbid: String, cursor: String?, completion: @escaping @MainActor (Result<DulcetDiscoverPage, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.artistAlbums(mbid: mbid, cursor: cursor) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { self.remember(value) }
                deliver(self.result(response.value.map { DulcetDiscoverPage(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func album(mbid: String, releaseId: String?, completion: @escaping @MainActor (Result<DulcetDiscoverAlbum, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.album(mbid: mbid, releaseId: releaseId) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { self.remember(value.item); self.remember(value.tracks) }
                deliver(self.result(response.value.map { DulcetDiscoverAlbum(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func albumTracks(mbid: String, releaseId: String, cursor: String?, completion: @escaping @MainActor (Result<DulcetDiscoverPage, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.albumTracks(mbid: mbid, releaseId: releaseId, cursor: cursor) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { self.remember(value) }
                deliver(self.result(response.value.map { DulcetDiscoverPage(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func completeAlbum(id: String, completion: @escaping @MainActor (Result<DulcetDiscoverPage, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.completeAlbum(id: id) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                if let value = response.value { self.remember(value) }
                deliver(self.result(response.value.map { DulcetDiscoverPage(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func artwork(artworkId: String, completion: @escaping @MainActor (Result<Data, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let request = CoverRequest()
        let start: @MainActor () -> Void = { [weak self] in
            guard let self, !self.closed else { return }
            request.operation = self.client.artwork(artworkId: artworkId) { [weak self] response in
                MainActor.assumeIsolated {
                    request.end()
                    guard let self, !self.closed else { return }
                    deliver(self.result(response.bytes.map { $0 as Data }, response.error))
                }
            }
        }
        if let artworkFetchGate { request.place = artworkFetchGate.whenOpen(start) } else { start() }
        if request.isOver { request.end() }
        return lifetime.operation { request.operation?.cancel(); request.end(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func add(item: DulcetDiscoverItem, source: DulcetWishSource, completion: @escaping @MainActor (Result<DulcetWishEnqueued, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        guard let coreItem = items[item] ?? song(item) else { deliver(.failure(.init(code: "invalid-response"))); return DulcetDiscoverCancellation {} }
        let operation = client.add(item: coreItem, source: AppleWishSource(type: source.type, id: source.id)) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                deliver(self.result(response.value.map { DulcetWishEnqueued(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func remove(rowKey: String, completion: @escaping @MainActor (Result<DulcetWishEnqueued, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        let operation = client.remove(rowKey: rowKey) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                deliver(self.result(response.value.map { DulcetWishEnqueued(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func reject(item: DulcetDiscoverItem, libraryItem: DulcetDiscoverLibraryRef, wishId: String?, completion: @escaping @MainActor (Result<DulcetWishEnqueued, DulcetDiscoverFailure>) -> Void) -> any DulcetLibraryReaderCancellable {
        let deliver = lifetime.delivery(completion)
        guard !closed else { return DulcetDiscoverCancellation {} }
        guard let target = item.target else { deliver(.failure(.init(code: "invalid-response"))); return DulcetDiscoverCancellation {} }
        let operation = client.rejectTarget(target: AppleDiscoverTarget(kind: target.kind, mbid: target.mbid), libraryItem: AppleDiscoverLibraryRef(providerInstanceId: libraryItem.providerInstanceId, type: libraryItem.type, id: libraryItem.id), wishId: wishId) { [weak self] response in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                deliver(self.result(response.value.map { DulcetWishEnqueued(copy: $0) }, response.error))
            }
        }
        return lifetime.operation { operation.cancel(); deliver(.failure(.init(code: "cancelled"))) }
    }
    func close() {
        guard !closed else { return }; closed = true
        client.close()
        lifetime.close()
        items.removeAll()
    }
}

private final class DulcetCoreDiscoverListener: NSObject, AppleDiscoverListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetCoreDiscoverDelivery) -> Void
    init(_ handler: @escaping @MainActor (DulcetCoreDiscoverDelivery) -> Void) { self.handler = handler }
    func onPublication(publication: AppleDiscoverPublication) {
        let delivery = DulcetCoreDiscoverDelivery(value: publication)
        MainActor.assumeIsolated { handler(delivery) }
    }
}

private struct DulcetCoreDiscoverDelivery: @unchecked Sendable { let value: AppleDiscoverPublication }


extension DulcetCoreLibraryReader: DulcetLibrarySongLookingUp {
    func lookupLibrarySong(_ reference: DulcetDiscoverLibraryRef,
                           completion: @escaping @MainActor (DulcetReaderItem?) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = client.lookupLibrarySong(reference: AppleDiscoverLibraryRef(
            providerInstanceId: reference.providerInstanceId, type: reference.type, id: reference.id)) { result in
            MainActor.assumeIsolated {
                // No Kotlin result or item is retained by a view or completion.
                completion(result.item.flatMap(Self.copy))
            }
        }
        return DulcetDiscoverCancellation { operation.cancel() }
    }
}

extension DulcetDiscoverPlaylistSummary {
    init(copy v: AppleDiscoverPlaylistSummary) {
        self.init(id: v.id, title: v.title, creator: v.creator, trackCount: v.trackCount?.intValue, artworkId: v.artworkId)
    }
}
extension DulcetDiscoverPlaylistEntry {
    init(copy v: AppleDiscoverPlaylistEntry) {
        self.init(position: Int(v.position), item: .init(copy: v.item))
    }
}
extension DulcetDiscoverPlaylistList {
    init(copy v: AppleDiscoverPlaylistList) {
        self.init(items: (0..<v.itemCount).compactMap { v.itemAt(index: $0) }.map { .init(copy: $0) }, nextCursor: v.nextCursor, age: .init(copy: v.age), refreshError: v.refreshError.map { .init(copy: $0) })
    }
}
extension DulcetDiscoverPlaylist {
    init(copy v: AppleDiscoverPlaylist) {
        self.init(summary: .init(copy: v.summary), entries: (0..<v.entryCount).compactMap { v.entryAt(index: $0) }.map { .init(copy: $0) }, nextCursor: v.nextCursor, age: .init(copy: v.age), refreshError: v.refreshError.map { .init(copy: $0) })
    }
}
extension DulcetDiscoverShelfPage {
    init(copy v: AppleDiscoverShelfPage) {
        self.init(id: v.id, items: (0..<v.itemCount).compactMap { v.itemAt(index: $0) }.map { .init(copy: $0) }, playlists: (0..<v.playlistCount).compactMap { v.playlistAt(index: $0) }.map { .init(copy: $0) }, nextCursor: v.nextCursor, age: .init(copy: v.age), refreshError: v.refreshError.map { .init(copy: $0) })
    }
}
extension DulcetDiscoverShelfState {
    init(copy v: AppleDiscoverShelfState) {
        self.init(id: v.id, page: v.page.map { .init(copy: $0) }, loading: v.loading, error: v.error.map { .init(copy: $0) })
    }
}
extension DulcetDiscoverHome {
    init(copy v: AppleDiscoverHome) {
        self.init(shelves: (0..<v.shelfCount).compactMap { v.shelfAt(index: $0) }.map { .init(copy: $0) }, recentWishes: (0..<v.recentWishCount).compactMap { v.recentWishAt(index: $0) }.map { .init(copy: $0) }, wishesLoading: v.wishesLoading, wishesSettled: v.wishesSettled, wishesError: v.wishesError.map { .init(copy: $0) })
    }
}
