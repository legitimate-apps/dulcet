package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.dj.DjFiles
import com.legitimateapps.dulcet.server.dj.DjRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun djHandlers(ctx: ServerContext): Map<String, Handler> = mapOf(
    "getDulcetDjChanges" to { call -> extensionCall {
        val songs = call.params("song")
        require(songs.size <= 12 && songs.none(String::isEmpty))
        fun percent(name: String, default: Int) = call.param(name)?.toInt()?.also { require(it in 0..100) } ?: default
        val from = call.param("from")?.toLong()?.also { require(it >= 0) }
        val gain = call.param("gain")?.toBigDecimal()?.toDouble()?.also { require(it in -60.0..20.0) }
        val mix = call.param("mix")?.also { require(DjFiles.valid.matches(it)) }
        val request = DjRequest(songs, percent("keep", 60), percent("show", 50), from, gain, mix)
        withContext(Dispatchers.IO) { extensionReply("dulcetDj", ctx.dj.changes(call.user.id, call.required("c"), request)) }
    } },
    "getDulcetDjOrder" to { call -> extensionCall {
        val songs = call.params("song")
        require(songs.size in 3..2000 && songs.none(String::isEmpty))
        extensionReply("dulcetDjOrder", ctx.dj.questions.order(call.user.id, songs))
    } },
    "getDulcetDjNext" to { call -> extensionCall {
        val id = call.required("id")
        val count = call.param("count")?.toInt()?.also { require(it in 1..20) } ?: 6
        val not = call.params("not")
        require(not.size <= 2000 && not.none(String::isEmpty))
        val answer = ctx.dj.questions.next(call.user.id, id, count, not)
        ok {
            child("dulcetDjNext") {
                this["worker"] = answer.worker
                this["state"] = answer.state
                emptyList("song")
                answer.songs.forEach { add(it) }
            }
        }
    } },
)
