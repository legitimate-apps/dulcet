package com.legitimateapps.dulcet.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * How two songs that follow each other are joined (`dulcetDj`): a file that begins in the instant [from] is left, the
 * two songs mixed, and goes on as [to] to its end. All times are milliseconds.
 */
public class DjChange internal constructor(
    public val from: String,
    public val to: String,
    /** The file, for `stream`; null while there is none. */
    public val id: String?,
    /** It is being made. Neither this nor an [id]: these two simply follow each other. */
    public val isComing: Boolean,
    /** Where [from] is left, on its own clock. */
    public val exitAt: Long,
    /** What the clock of [to] shows where the file begins; below zero when that is before the song does. */
    public val offset: Long,
    /** From here in the file on, [to] is the one that plays. */
    public val showsAt: Long,
    /** Of the whole file. */
    public val duration: Long,
    /** The level [to] has in the file, in decibels from its own. The file is played as it is. */
    public val gain: Double,
    public val way: String?,
)

/** The same songs in the order in which each goes well into the next one (`dulcetDj` version 2). */
internal object DjOrder {
    const val VERSION = 2
    const val ENDPOINT = "getDulcetDjOrder"

    /** Null when there is none; otherwise every song asked for, the first one first. */
    fun parse(order: JsonObject): List<String>? {
        fun text(value: JsonObject, name: String) = (value[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (text(order, "state") != "ready") return null
        return (order["song"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let { song -> text(song, "id") } }
    }
}

/** What the mixer behind the server has for the songs that come. */
public class DjRow internal constructor(public val isMixerThere: Boolean, public val changes: List<DjChange>) {
    internal companion object {
        const val EXTENSION = "dulcetDj"
        const val VERSION = 1
        const val ENDPOINT = "getDulcetDjChanges"

        fun parse(row: JsonObject): DjRow = DjRow(
            isMixerThere = (row["worker"] as? JsonPrimitive)?.booleanOrNull == true,
            changes = (row["change"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::change) },
        )

        /** One that doesn't add up is none: a wrong place in a song is worse than an ordinary next one. */
        private fun change(value: JsonObject): DjChange? {
            fun text(name: String) = (value[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            fun time(name: String) = (value[name] as? JsonPrimitive)?.longOrNull
            val state = text("state")
            val exitAt = time("exitAt") ?: 0
            val showsAt = time("showsAt") ?: -1
            val duration = time("duration") ?: 0
            val offset = time("offset")
            val isReady = state == "ready" && exitAt > 0 && offset != null && showsAt >= 0 && duration > showsAt && duration + offset > 0
            return DjChange(
                from = text("from") ?: return null, to = text("to") ?: return null,
                id = if (isReady) text("id")?.takeIf(FILE::matches) else null, isComing = state == "making",
                exitAt = exitAt, offset = offset ?: 0, showsAt = maxOf(0, showsAt), duration = duration,
                gain = (value["gain"] as? JsonPrimitive)?.doubleOrNull ?: 0.0, way = text("way"),
            )
        }

        private val FILE = Regex("[a-z0-9]{12,64}")
    }
}
