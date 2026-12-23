package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.ServerContext
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.http.HttpMethod
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.RoutingHandler
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.runBlocking

/**
 * Runs all of [block] as one transaction: everything it reads is one state of the database, and what
 * it finds out about who is asking still holds when it writes. A block that was to read and has to
 * write is run again from the start as a write, and one that met covers nobody has read yet again
 * once they are read, with nothing left of the first time in the database, so it must have no other effects and wait for nothing outside the database.
 */
internal suspend fun <T> ServerContext.whole(write: Boolean, block: suspend () -> T): T {
    // Inside a transaction a coroutine may not change threads; runBlocking keeps it on this one.
    if (db.heldByCurrentThread()) return block()
    return apiMedia.withCovers {
        // What a write did for an answer that still lacks covers goes back, and is done again with them.
        fun answer() = runBlocking { block() }.also { RequestFiles.requireReady() }
        if (write) db.write { answer() } else db.read { answer() }
    }
}

/** Routes whose handler is one transaction, with the check of the token in it; the answer is sent after it. */
internal class WholeRoutes(private val route: Route, private val ctx: ServerContext) {
    fun get(path: String, handler: RoutingHandler) = route.get(path) { answer(false, handler) }
    fun put(path: String, handler: RoutingHandler) = route.put(path) { answer(true, handler) }
    fun patch(path: String, handler: RoutingHandler) = route.patch(path) { answer(true, handler) }
    fun delete(path: String, handler: RoutingHandler) = route.delete(path) { answer(true, handler) }
    /** [write] is false for a question too long for an address. */
    fun post(path: String, write: Boolean = true, handler: RoutingHandler) = route.post(path) { answer(write, handler) }

    private suspend fun RoutingContext.answer(write: Boolean, handler: RoutingHandler) {
        val context = this
        if (call.request.httpMethod != HttpMethod.Get) call.receiveBody()
        val keep = call.keeping()
        call.reply(call.buffered { ctx.whole(write || keep != null) { call.startAnswer(); context.handler(); call.finishedAnswer().also { keep?.invoke(it) } } })
    }
}

internal fun Route.whole(ctx: ServerContext) = WholeRoutes(this, ctx)
