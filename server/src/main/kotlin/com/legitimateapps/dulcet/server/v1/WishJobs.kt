package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.integrations.LidarrWishes
import com.legitimateapps.dulcet.server.wishlist.WishJobs
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

/** The routes and tools of [WishJobs]. What a worker sends is text from outside: limited in length, and only ever shown. */
class ApiWishJobs(private val ctx: ServerContext) {
    private val jobs get() = ctx.wishJobs

    fun requireEnabled() { if (!ctx.config.discover.wishlistEnabled) throw ApiProblem(404, "not-found") }

    fun install(route: Route) {
        with(route.whole(ctx)) {
            get("/wish-jobs") { val p = call.principal(ctx, WishJobs.SCOPE); requireEnabled(); call.send(jobs.list(WishJobs.Worker(p), call.request.queryParameters["state"])) }
            get("/wish-jobs/{jobId}") { val p = call.principal(ctx, WishJobs.SCOPE); requireEnabled(); call.send(jobs.get(WishJobs.Worker(p), call.job())) }
            patch("/wish-jobs/{jobId}") { val p = call.principal(ctx, WishJobs.SCOPE); requireEnabled(); call.send(update(p, call.job(), call.body()), cacheable = false) }
            post("/wish-jobs/{jobId}/alive") { val p = call.principal(ctx, WishJobs.SCOPE); requireEnabled(); call.send(j("state" to jobs.alive(WishJobs.Worker(p), call.job())), cacheable = false) }
            post("/wish-jobs/{jobId}/finish") { val p = call.principal(ctx, WishJobs.SCOPE); requireEnabled(); call.send(finish(p, call.job(), call.body()), cacheable = false) }
            get("/admin/wish-delivery") { call.admin(); call.send(jobs.deliveryJson()) }
            put("/admin/wish-delivery") {
                call.admin(); val body = call.body()
                call.send(jobs.setDelivery(body.text("to", 20) ?: refuse("to is required"), body.flag("approval"), body.flag("includeEarlier")), cacheable = false)
            }
            post("/admin/wishes/{wishId}/approve") { call.admin(); call.send(wishJson(ctx.wishlist.present(jobs.approve(call.parameters["wishId"]!!))), cacheable = false) }
            get("/admin/connections/lidarr") { call.admin(); call.send(jobs.connectionJson()) }
            put("/admin/connections/lidarr") { call.admin(); call.send(jobs.connect(change(call.body())), cacheable = false) }
            delete("/admin/connections/lidarr") { call.admin(); jobs.disconnect(); call.send(JsonNull, 204) }
        }
        // These may ask somebody else's server first, so they stay out of a transaction.
        route.post("/wish-jobs/claim") {
            val p = call.principal(ctx, WishJobs.SCOPE); requireEnabled()
            val job = claim(p, call.body()) ?: return@post call.send(JsonNull, 204)
            call.send(job, cacheable = false)
        }
        route.post("/admin/connections/lidarr/test") {
            call.admin(); val connection = jobs.changed(change(call.body()))
            call.send(LidarrWishes.test(ctx.discoverHttp, connection), cacheable = false)
        }
    }
    private suspend fun ApplicationCall.admin(): Principal = principal(ctx, "admin").also {
        requireEnabled()
        if (!it.user.isAdmin) throw ApiProblem(403, "permission-denied")
    }
    private fun ApplicationCall.job() = parameters["jobId"]!!

    suspend fun claim(p: Principal, body: JsonObject): JsonObject? {
        val worker = body["worker"] as? JsonObject ?: refuse("worker is required")
        val id = worker.text("id", 40)?.takeIf { it.matches(plainId) } ?: refuse("A worker's id is made of lowercase letters, digits, dots and dashes")
        return jobs.claim(WishJobs.Worker(p), id, worker.text("name", 80) ?: refuse("A worker needs a name"))
    }
    fun finish(p: Principal, id: String, body: JsonObject): JsonObject =
        j("state" to jobs.finish(WishJobs.Worker(p), id, body.text("outcome", 20) ?: refuse("outcome is required"), body.text("reference", 200), body.text("note", 1000)))
    fun update(p: Principal, id: String, body: JsonObject): JsonObject =
        jobs.update(WishJobs.Worker(p), id, body.text("state", 20) ?: refuse("state is required"), body.text("note", 1000), "note" in body)
    fun list(p: Principal, state: String?): JsonObject = jobs.list(WishJobs.Worker(p), state)

    private fun change(body: JsonObject) = WishJobs.ConnectionChange(body.text("url", 500), body.text("apiKey", 200), body.text("rootFolder", 500), body.number("qualityProfile"), body.number("metadataProfile"))
    private fun refuse(detail: String): Nothing = throw ApiProblem(400, "invalid-request", detail)
    /** Absent, null and blank are the same: nothing was said. Control characters never get further than here. */
    private fun JsonObject.text(name: String, most: Int): String? {
        val value = get(name)?.takeIf { it != JsonNull } ?: return null
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: refuse("$name is text")
        if (text.codePointCount(0, text.length) > most) refuse("$name has at most $most characters")
        return text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().ifEmpty { null }
    }
    private fun JsonObject.flag(name: String): Boolean = get(name)?.takeIf { it != JsonNull }?.let { (it as? JsonPrimitive)?.takeUnless { flag -> flag.isString }?.booleanOrNull ?: refuse("$name is true or false") } ?: false
    private fun JsonObject.number(name: String): Int? = get(name)?.takeIf { it != JsonNull }?.let { (it as? JsonPrimitive)?.takeUnless { n -> n.isString }?.intOrNull?.takeIf { n -> n > 0 } ?: refuse("$name is a number") }

    private companion object { val plainId = Regex("[a-z0-9][a-z0-9.-]*") }
}
