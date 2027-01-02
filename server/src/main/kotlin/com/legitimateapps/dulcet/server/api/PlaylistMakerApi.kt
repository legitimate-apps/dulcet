package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.v1.j
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/**
 * `dulcetPlaylistMaker` (docs/dulcet-server/dulcet-playlist-maker-extension.md): a listener's own requests for playlists,
 * with the answers and the checks of Dulcet API. The worker that makes them is served by Dulcet API alone.
 */
fun playlistMakerHandlers(ctx: ServerContext): Map<String, Handler> {
    val maker = ctx.playlistMaker
    // What goes with a request is made from the whole library, which can take a while to read.
    fun handler(block: (Call) -> Reply): Handler = { call -> extensionCall { withContext(Dispatchers.IO) { block(call) } } }
    /** A list with one empty value is an empty list. */
    fun Call.list(name: String) = params(name).ifEmpty { null }?.filter(String::isNotEmpty)
    fun Call.change() = ctx.apiPlaylistMaker.change(j("title" to param("title"), "request" to param("request"), "maker" to param("maker"),
        "seeds" to list("seed")?.map { j("type" to it.substringBefore(':'), "id" to it.substringAfter(':', "")) }))
    /** The request a call names, or a new one made of what it says. */
    fun Call.recipe() = param("id") ?: maker.create(user, change()).getValue("id").jsonPrimitive.content
    /** With what `getCoverArt` can picture it with. */
    fun Call.pictured(recipe: JsonObject) = JsonObject(recipe + j("covers" to maker.covers(user, recipe)))
    fun Call.answer(recipe: JsonObject) = extensionReply("dulcetPlaylistRecipe", pictured(recipe))
    return mapOf(
        "getDulcetPlaylistMaker" to handler { c -> extensionReply("dulcetPlaylistMaker", maker.taste(c.user)) },
        "setDulcetPlaylistMaker" to handler { c -> extensionReply("dulcetPlaylistMaker", ctx.apiPlaylistMaker.describe(c.user, j("about" to c.param("about"), "never" to c.list("never"), "timeZone" to c.param("timeZone")))) },
        "getDulcetPlaylistRecipes" to handler { c -> extensionReply("dulcetPlaylistRecipes", j("items" to maker.list(c.user).map { c.pictured(it) }), "recipe") },
        "getDulcetPlaylistRecipe" to handler { c -> c.answer(maker.get(c.user, c.required("id"))) },
        "getDulcetPlaylistIngredients" to handler { c -> extensionReply("dulcetPlaylistIngredients", maker.ingredients(c.user, c.param("id"), c.change())) },
        "saveDulcetPlaylistRecipe" to handler { c -> c.answer(if (c.param("id") == null) maker.create(c.user, c.change()) else maker.change(c.user, c.required("id"), c.change())) },
        "removeDulcetPlaylistRecipe" to handler { c -> maker.pass(c.user, c.required("id")); ok() },
        "askDulcetPlaylistQuestions" to handler { c -> c.answer(maker.ask(c.user, c.recipe())) },
        "makeDulcetPlaylist" to handler { c -> c.answer(maker.make(c.user, c.recipe(), c.change())) },
        "cancelDulcetPlaylist" to handler { c -> c.answer(maker.cancel(c.user, c.required("id"))) },
        "undoDulcetPlaylist" to handler { c -> c.answer(maker.undo(c.user, c.required("id"))) },
    )
}
