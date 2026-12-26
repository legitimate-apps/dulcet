package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.media.RequestFiles
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

/** The fixture adapter and local administrators can trigger and observe the same scanner. */
class ApiScans(private val ctx:ServerContext) {
    init { ctx.db.write {
        execute("CREATE TABLE IF NOT EXISTS api_scan(id TEXT PRIMARY KEY,created INTEGER NOT NULL,payload TEXT NOT NULL)")
        // The scanner runs in this process. An unfinished persisted record cannot be resumed after
        // restart and must not prevent a new scan from being requested.
        query("SELECT id,payload FROM api_scan") { it.string("id") to Json.parseToJsonElement(it.string("payload")).jsonObject }
            .filter { (_,value) -> value["state"]?.jsonPrimitive?.content in setOf("queued","running") }
            .forEach { (id,value) -> execute("UPDATE api_scan SET payload=? WHERE id=?",JsonObject(value+j("state" to "failed","finishedAt" to iso(System.currentTimeMillis()),"error" to "Scan interrupted by server restart; request a new scan")).toString(),id) }
    } }
    private val observed=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val pending=java.util.concurrent.ConcurrentHashMap<String,JsonObject>()

    private fun save(id:String,completed:JsonObject,delay:Long=1) {
        if(ctx.db.closed) return
        try {
            ctx.db.write { execute("UPDATE api_scan SET payload=? WHERE id=?",completed.toString(),id) }
            pending.remove(id)
            observed.remove(id)
        } catch(_:Exception) {
            java.util.concurrent.CompletableFuture.delayedExecutor(delay,java.util.concurrent.TimeUnit.SECONDS)
                .execute { save(id,completed,minOf(60L,delay*2)) }
        }
    }

    private fun observe(run:com.legitimateapps.dulcet.server.scan.Scanner.Run,value:JsonObject) {
        if(!observed.add(run.id)) return
        run.completion.whenComplete { result,error ->
            val outcome=if(error!=null || result==null) {
                j("state" to "failed","error" to "Scan failed; catalog retained")
            } else {
                j("state" to if(result.refused==null) "completed" else "failed",
                    "counts" to j("added" to result.added,"updated" to result.updated,"removed" to result.removed)) +
                    if(result.refused!=null) j("error" to result.refused) else j()
            }
            val completed=JsonObject(value+outcome+j("finishedAt" to iso(System.currentTimeMillis())))
            pending[run.id]=completed
            // Joining a scan that just finished can run this callback inside the request transaction.
            if(ctx.db.heldByCurrentThread()) com.legitimateapps.dulcet.server.api.launchBackground { save(run.id,completed) }
            else save(run.id,completed)
        }
    }
    private fun find(id:String):JsonObject?=pending[id] ?: ctx.db.read { string("SELECT payload FROM api_scan WHERE id=?",id)?.let { Json.parseToJsonElement(it).jsonObject } }
    fun install(plain:Route) {
        val route=plain.whole(ctx)
        route.get("/admin/scans") {
            call.principal(ctx,"admin")
            call.send(j("items" to ctx.db.read { query("SELECT id,payload FROM api_scan ORDER BY created DESC,id DESC LIMIT 100") {
                pending[it.string("id")] ?: Json.parseToJsonElement(it.string("payload"))
            } }))
        }
        route.get("/admin/scans/{scanId}") {
            call.principal(ctx,"admin");call.send(find(call.parameters["scanId"]!!) ?: throw ApiProblem(404,"not-found"))
        }
        route.post("/admin/scans") {
            call.principal(ctx,"admin")
            val body=if(call.request.headers["Content-Length"]=="0" || call.request.headers["Content-Type"]==null) j() else call.body()
            val kind=body["kind"]?.jsonPrimitive?.content ?: "quick"
            if(kind !in setOf("quick","full")) throw ApiProblem(400,"invalid-request")
            val result=ctx.db.write {
                var reserved: (() -> Unit)? = null
                val run=ctx.scanner.startOrJoin(force=kind=="full") { reserved=it }
                reserved?.let { work ->
                    RequestFiles.onAbort { ctx.scanner.cancelReservation(run,it) }
                    RequestFiles.afterAnswer { com.legitimateapps.dulcet.server.api.launchBackground(work) }
                }
                val value=find(run.id) ?: j("id" to run.id,"kind" to if(run.force) "full" else "quick","state" to "running","startedAt" to iso(run.startedAt),"finishedAt" to null).also {
                    execute("INSERT INTO api_scan VALUES(?,?,?)",run.id,run.startedAt,it.toString())
                }
                observe(run,value)
                find(run.id) ?: value
            }
            call.header("Location",call.apiLocation("/dulcet/v1/admin/scans/${result["id"]!!.jsonPrimitive.content}"))
            call.send(result,202)
        }
    }
}
