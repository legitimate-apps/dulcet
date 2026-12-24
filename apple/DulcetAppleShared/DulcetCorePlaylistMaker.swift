import DulcetCore
import DulcetKit
import Foundation

// Playlists made on request (spec §30.6) over the core's client, which completes on the main thread.

extension DulcetCoreLibraryReader: DulcetPlaylistMaking {
    private var maker: ApplePlaylistMakerClient { ApplePlaylistMakerClient(reader: client) }

    func readPlaylistMaker(cached: Bool, completion: @escaping @MainActor (DulcetPlaylistMakerPage?) -> Void) {
        let server = myLibraryServerID
        let done: (ApplePlaylistMakerOutcome) -> Void = { outcome in
            let copy = outcome.page.map { page in
                DulcetPlaylistMakerPage(makers: page.makers.map { .init(id: $0.id, name: $0.name, isHere: $0.here) },
                                        recipes: page.recipes.map { DulcetPlaylistRecipe(core: $0, on: server) })
            }
            MainActor.assumeIsolated { completion(copy) }
        }
        _ = cached ? maker.cachedPage(completion: done) : maker.page(timeZone: TimeZone.current.identifier, completion: done)
    }

    func callPlaylistRecipe(_ call: DulcetPlaylistRecipeCall,
                            completion: @escaping @MainActor (Result<DulcetPlaylistRecipe?, DulcetPlaylistMakerFailure>) -> Void) {
        let server = myLibraryServerID
        let done: (ApplePlaylistRecipeOutcome) -> Void = { outcome in
            let copy: Result<DulcetPlaylistRecipe?, DulcetPlaylistMakerFailure> = outcome.errorKind.map {
                .failure(DulcetPlaylistMakerFailure(kind: DulcetReaderErrorKind(coreName: $0)))
            } ?? .success(outcome.recipe.map { DulcetPlaylistRecipe(core: $0, on: server) })
            MainActor.assumeIsolated { completion(copy) }
        }
        switch call {
        case let .artist(rawID): _ = maker.artist(rawId: rawID, completion: done)
        case let .read(id): _ = maker.recipe(id: id, completion: done)
        case let .make(id, asked): _ = maker.make(id: id, asked: asked.core, completion: done)
        case let .cancel(id): _ = maker.cancel(id: id, completion: done)
        case let .undo(id): _ = maker.undo(id: id, completion: done)
        case let .remove(id): _ = maker.remove(id: id, completion: done)
        }
    }

    func readPlaylistIngredients(id: String, asked: DulcetPlaylistRequest,
                                 completion: @escaping @MainActor ([DulcetPlaylistIngredient]?) -> Void) {
        _ = maker.ingredients(id: id, asked: asked.core) { outcome in
            let copy = outcome.items?.map {
                DulcetPlaylistIngredient(kind: $0.kind, name: $0.name, count: $0.count?.intValue, text: $0.text)
            }
            MainActor.assumeIsolated { completion(copy) }
        }
    }
}

private extension DulcetPlaylistRequest {
    var core: PlaylistRequest { PlaylistRequest(request: request, maker: makerID) }
}

private extension DulcetPlaylistRecipe {
    init(core recipe: PlaylistRecipe, on server: String) {
        self.init(id: recipe.id, state: recipe.state, isSuggested: recipe.origin == "suggested", title: recipe.title, request: recipe.request,
                  makerID: recipe.maker, covers: recipe.covers, serverID: server, considered: Int(recipe.progress?.considered ?? 0),
                  failed: recipe.problem != nil, isMakerFull: recipe.problem == "maker-full", playlistRawID: recipe.playlistId, madeAt: recipe.madeAt,
                  newSongs: Int(recipe.newSongs), canUndo: recipe.canUndo,
                  notes: Dictionary(recipe.notes.map { ($0.trackId, $0.note) }, uniquingKeysWith: { first, _ in first }),
                  missing: recipe.missing.map { .init(artist: $0.artist, title: $0.title) })
    }
}
