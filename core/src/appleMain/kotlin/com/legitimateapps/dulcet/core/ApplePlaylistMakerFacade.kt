package com.legitimateapps.dulcet.core

/** [page] is null when it could not be read, or, for the cached page, never was. */
public class ApplePlaylistMakerOutcome internal constructor(public val page: PlaylistMakerPage?, public val errorKind: String?)

/** Without an [errorKind], a [recipe] that is null isn't there: an artist with too few songs has no outline. */
public class ApplePlaylistRecipeOutcome internal constructor(public val recipe: PlaylistRecipe?, public val errorKind: String?)

public class ApplePlaylistIngredientsOutcome internal constructor(public val items: List<PlaylistIngredient>?, public val errorKind: String?)

/** Playlists made on request (§30.6), through the account's open reader. */
public class ApplePlaylistMakerClient(private val reader: AppleLibraryReaderClient) {
    /** What this device last read, without a request. */
    public fun cachedPage(completion: (ApplePlaylistMakerOutcome) -> Unit): AppleLibraryReaderOperation = page(completion) { it.cachedPage() }

    public fun page(completion: (ApplePlaylistMakerOutcome) -> Unit): AppleLibraryReaderOperation = page(completion) { it.page() }

    /** What the listener says of themselves; null leaves one of the two as it is. The answer has no requests in it. */
    public fun describe(about: String?, never: List<String>?, completion: (ApplePlaylistMakerOutcome) -> Unit): AppleLibraryReaderOperation =
        page(completion) { it.describe(about, never) }

    /** The outline on an artist's page, or the request behind the playlist made of it. */
    public fun artist(rawId: String, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation = recipe(completion) { it.artist(rawId) }

    public fun recipe(id: String, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation = recipe(completion) { it.recipe(id) }

    /** Keeps a request, a new one without [id], and has nothing made. */
    public fun save(id: String?, asked: PlaylistRequest, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation =
        recipe(completion) { it.save(id, asked) }

    public fun make(id: String?, asked: PlaylistRequest, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation =
        recipe(completion) { it.make(id, asked) }

    public fun ask(id: String?, asked: PlaylistRequest, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation =
        recipe(completion) { it.ask(id, asked) }

    public fun cancel(id: String, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation = recipe(completion) { it.cancel(id) }

    public fun undo(id: String, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation = recipe(completion) { it.undo(id) }

    public fun remove(id: String, completion: (ApplePlaylistRecipeOutcome) -> Unit): AppleLibraryReaderOperation = recipe(completion) { it.remove(id); null }

    public fun ingredients(id: String?, asked: PlaylistRequest, completion: (ApplePlaylistIngredientsOutcome) -> Unit): AppleLibraryReaderOperation =
        answer(completion, ::ApplePlaylistIngredientsOutcome) { it.ingredients(id, asked) }

    private fun page(completion: (ApplePlaylistMakerOutcome) -> Unit, work: suspend (PlaylistMakerReader) -> PlaylistMakerPage?) =
        answer(completion, ::ApplePlaylistMakerOutcome, work)

    private fun recipe(completion: (ApplePlaylistRecipeOutcome) -> Unit, work: suspend (PlaylistMakerReader) -> PlaylistRecipe?) =
        answer(completion, ::ApplePlaylistRecipeOutcome, work)

    private fun <V, T> answer(completion: (T) -> Unit, outcome: (V?, String?) -> T, work: suspend (PlaylistMakerReader) -> V?): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { outcome(null, it) }) { session ->
            try {
                outcome(work(session.playlistMaker), null)
            } catch (failure: LibraryRequestFailure) {
                outcome(null, failure.error.appleLibraryKind())
            }
        }
}
