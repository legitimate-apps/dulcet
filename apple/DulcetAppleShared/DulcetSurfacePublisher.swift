import DulcetKit
import Foundation
import Observation
#if !os(tvOS)
import WidgetKit
#endif

/// Publishes only when displayed metadata changes, never on the player's position samples.
@MainActor
final class DulcetSurfacePublisher {
    static let shared = DulcetSurfacePublisher()
    private weak var store: DulcetPresentationStore?
    private var previous: DulcetSurfaceSnapshot?
    private var accountID: String?
    private let pinnedWindow = DulcetLibraryWindowModel(query: .pinned)
    func attach(_ store: DulcetPresentationStore) { self.store = store; observe() }
    private func observe() {
        withObservationTracking { refresh() } onChange: {
            Task { @MainActor [weak self] in self?.observe() }
        }
    }
    private func refresh() {
        guard let store else { return }
        let provider = store.librarySession?.account?.providerInstanceID
        #if !os(tvOS)
        let defaults = Bundle.main.bundleIdentifier.flatMap { UserDefaults(suiteName: DulcetSurfaceSnapshot.groupID(bundleID: $0)) }
        if previous == nil, defaults?.string(forKey: "dulcet.surface.account") == provider, provider != nil {
            previous = .read(from: defaults)
            accountID = provider
        }
        #endif
        if accountID != provider { previous = nil; accountID = provider }
        if let session = store.librarySession { pinnedWindow.open(in: session) }
        else { pinnedWindow.close() }
        let now = provider == nil ? nil : store.snapshot.nowPlaying
        var value = DulcetSurfaceSnapshot(
            title: now?.current.title ?? "Dulcet",
            subtitle: now?.current.albumTitle ?? "Open your music library",
            isPlaying: now?.isPlaying ?? false,
            updatedAt: previous?.updatedAt ?? Date(),
            recent: store.librarySession?.account == nil ? [] : previous?.recent ?? [],
            pinned: DulcetSurfaceSnapshot.pinnedItems(window: pinnedWindow.window, providerID: provider,
                depth: store.librarySession?.libraryDepth ?? .init())
        )
        if let current = now?.current {
            let id = current.id.providerInstanceID + ":" + current.id.rawID
            value.recent.removeAll { $0.id == id }
            value.recent.insert(.init(id: id, title: current.title, providerID: current.id.providerInstanceID, rawID: current.id.rawID), at: 0)
            value.recent = Array(value.recent.prefix(4))
        }
        guard value != previous else { return }
        value.updatedAt = Date()
        previous = value
        #if !os(tvOS)
        guard let bundleID = Bundle.main.bundleIdentifier,
              ["com.legitimateapps.dulcet", "com.legitimateapps.dulcet.dev"].contains(bundleID) else { return }
        let group = DulcetSurfaceSnapshot.groupID(bundleID: bundleID)
        let sharedDefaults = UserDefaults(suiteName: group)
        value.write(to: sharedDefaults)
        sharedDefaults?.set(provider, forKey: "dulcet.surface.account")
        DulcetWidgetTimelineReloader.shared.schedule()
        #endif
    }
}

#if !os(tvOS)
/// Falls the three surface timelines' reloads together into one per burst, off the main actor.
///
/// Starting a track changes the snapshot several times in under a second -- now playing, then
/// recent, then pinned -- and each call used to reload all three timelines synchronously on the
/// main actor, so the work landed on the same thread that had just asked for playback to start.
/// A request fires a reload on this queue and sets a window; requests that arrive inside the
/// window collapse into one more reload when it closes (OBSERVED 2026-12-07).
final class DulcetWidgetTimelineReloader: @unchecked Sendable {
    static let shared = DulcetWidgetTimelineReloader()
    static let kinds = ["DulcetNowPlaying", "DulcetRecent", "DulcetPinned"]
    static let window: TimeInterval = 0.5

    private let queue = DispatchQueue(
        label: "com.legitimateapps.dulcet.widget-timeline-reloads",
        qos: .utility
    )
    private let lock = NSLock()
    private var reloadIsScheduled = false
    private var requestDuringWindow = false

    /// Never blocks the caller, and reloads at most once per `window` however often it is called.
    func schedule() {
        lock.lock()
        guard !reloadIsScheduled else {
            requestDuringWindow = true
            lock.unlock()
            return
        }
        reloadIsScheduled = true
        lock.unlock()
        queue.async { [self] in
            reload()
            queue.asyncAfter(deadline: .now() + Self.window) { [self] in
                lock.lock()
                let again = requestDuringWindow
                requestDuringWindow = false
                reloadIsScheduled = false
                lock.unlock()
                // A request that arrived during the window gets the reload this one deferred.
                if again { schedule() }
            }
        }
    }

    private func reload() {
        for kind in Self.kinds {
            WidgetCenter.shared.reloadTimelines(ofKind: kind)
        }
    }
}
#endif
