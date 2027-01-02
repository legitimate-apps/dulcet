#if os(iOS) || os(macOS)
import Foundation
import Observation

/// The cover of the song in the player, in a small file beside Home's.
///
/// The song goes on changing while the app is in the background and Home stands still, so the cover
/// is written by itself, with every song, and the next start has it in its first frame.
@MainActor
final class DulcetPlayerCoverFile {
    private static let name = "player"
    /// Covers the mini player on every screen.
    private static let size = DulcetArtworkSizeBucket.pixels256
    /// One small file, asked for before all others: it is there by the first frame, or that frame waits this long.
    private static let readLimit: DispatchTimeInterval = .milliseconds(40)

    private let files: DulcetPageFiles
    private let account: DulcetLibraryReaderAccount
    private var stored: DulcetStoredPages?
    private weak var store: DulcetPresentationStore?
    private var reference: DulcetArtworkReference?
    private var written: DulcetArtworkReference?
    private var load: (any DulcetArtworkFetchOperation)?

    init(files: DulcetPageFiles, account: DulcetLibraryReaderAccount) {
        self.files = files
        self.account = account
        stored = files.read(Self.name, account: account)
    }

    /// Hands over the stored cover once it is read, and from then on follows the player.
    func bring(to store: DulcetPresentationStore) {
        guard self.store !== store else { return }
        self.store = store
        if stored?.isFinished(within: Self.readLimit) == true { takeStored() }
        stored?.whenFinished { [weak self] in Task { @MainActor in self?.takeStored() } }
        // Not while a view is being drawn.
        Task { [weak self] in self?.follow() }
    }

    private func takeStored() {
        guard let store, let stored, stored.isFinished else { return }
        self.stored = nil
        store.bringArtwork(stored.pictures)
        guard !stored.pictures.isEmpty else { return }
        // Not while a view is being drawn.
        Task { store.playerCoverArrivals += 1 }
    }

    private func follow() {
        guard let store else { return }
        let (next, meteredBackground) = withObservationTracking {
            (store.snapshot.nowPlaying?.current.artwork.remoteReference,
             store.librarySession?.isMeteredBackground == true)
        } onChange: {
            Task { @MainActor [weak self] in self?.follow() }
        }
        guard let next else { return }
        if next == written { return }
        if next != reference {
            reference = next
            load?.cancel()
            load = nil
        }
        if write(next) {
            written = next
            load?.cancel()
            load = nil
            return
        }
        guard !meteredBackground else {
            load?.cancel()
            load = nil
            return
        }
        guard load == nil else { return }
        load = store.loadArtwork(next, sizeBucket: Self.size) { [weak self] _ in
            guard let self, reference == next else { return }
            load = nil
            if write(next) { written = next }
        }
    }

    private func write(_ reference: DulcetArtworkReference) -> Bool {
        // Signed out or another account: its files are gone and stay gone.
        guard let store, store.librarySession?.playerCover === self else { return true }
        guard let found = store.artworkData(reference, sizeBucket: Self.size) else { return false }
        files.write(.init(owner: DulcetPageFiles.owner(account), shelves: [:], artists: [],
                          pictures: [.init(found, for: reference)], coverless: [], savedSongs: [:]), as: Self.name)
        return true
    }
}
#endif
