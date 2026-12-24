#if os(iOS) || os(macOS)
import SwiftUI

/// Asks the server, once an album's songs stand on its page, whether some of the album are missing there. The page never
/// waits for the answer, and asks again only when a song has come or gone.
struct DulcetCompleteAlbumLookup: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    /// Nil while there is nothing to ask about.
    let album: DulcetProviderItemID?
    let songs: Int
    @Binding var found: DulcetDiscoverDestination?
    @State private var lookup: (any DulcetLibraryReaderCancellable)?

    private struct Question: Equatable {
        let album: DulcetProviderItemID
        let songs: Int
    }
    private var question: Question? {
        guard let album, songs > 0, let session = store.librarySession,
              session.discoverPublication?.access.requestsAvailable == true else { return nil }
        return Question(album: album, songs: songs)
    }

    func body(content: Content) -> some View {
        content.onChange(of: question, initial: true) { _, question in
            guard let question, let reader = store.librarySession?.discover else { return }
            lookup?.cancel()
            lookup = reader.completeAlbum(id: question.album.rawID) { result in
                guard case let .success(page) = result else { return }
                found = page.items.first.map { DulcetDiscoverDestination(item: $0) }
            }
        }
    }
}
#endif
