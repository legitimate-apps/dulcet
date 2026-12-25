package com.legitimateapps.dulcet.join

import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Executes join-exchange.json, the same cases the Apple apps run: how a new device proves a code or a QR. */
class JoinExchangeVectorsTest {
    @Test fun vectors() {
        val source = requireNotNull(javaClass.classLoader.getResourceAsStream("join-exchange.json"))
            .bufferedReader().use { it.readText() }
        val cases = Json.parseToJsonElement(source).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val id = case.text("id")
            assertEquals(case.getValue("expected"), run(case.text("operation"), case.getValue("input").jsonObject), id)
        }
    }

    private fun run(operation: String, i: JsonObject): JsonElement = when (operation) {
        "map" -> JsonPrimitive(Curve25519Map.point(i.bytes("bytes")).hex())
        "map-many" -> {
            val all = MessageDigest.getInstance("SHA-256")
            repeat(i.getValue("count").jsonPrimitive.int) { n ->
                val input = i.bytes("seed") + ByteBuffer.allocate(4).putInt(n).array()
                all.update(Curve25519Map.point(MessageDigest.getInstance("SHA-256").digest(input)))
            }
            JsonPrimitive(all.digest().hex())
        }
        "generator" -> buildJsonObject {
            put("string", JoinExchange.generatorString(i.bytes("secret"), i.bytes("ci"), i.bytes("sid")).hex())
            put("point", JoinExchange.generator(i.bytes("secret"), i.bytes("ci"), i.bytes("sid")).hex())
        }
        "multiply" -> outcome { JoinExchange.multiply(i.bytes("scalar"), i.bytes("point")).hex() }
        "isk" -> JsonPrimitive(
            JoinExchange.isk(i.bytes("sid"), i.bytes("k"), i.bytes("ya"), i.bytes("ada"), i.bytes("yb"), i.bytes("adb")).hex()
        )
        "exchange" -> exchange(i)
        "refused" -> {
            val joiner = side(JoinExchange.Role.JOINER, i)
            val helper = side(JoinExchange.Role.HELPER, JsonObject(i + i.getValue("helperSees").jsonObject))
            val joined = joiner.finish(helper.share)
            val helped = helper.finish(joiner.share)
            outcome { joined.confirm(helped.tag).let { "accepted" } }
                .also { assertEquals(it, outcome { helped.confirm(joined.tag).let { "accepted" } }) }
        }
        "reflected" -> side(JoinExchange.Role.JOINER, i).let { joiner -> outcome { joiner.finish(joiner.share).let { "accepted" } } }
        "name" -> JsonPrimitive(JoinSession.clean(i.text("name")))
        else -> error("Unknown join operation $operation")
    }

    private fun exchange(i: JsonObject): JsonElement {
        val joiner = side(JoinExchange.Role.JOINER, i)
        val helper = side(JoinExchange.Role.HELPER, i)
        val joined = joiner.finish(helper.share)
        val helped = helper.finish(joiner.share)
        val joinerLine = joined.confirm(helped.tag)
        val helperLine = helped.confirm(joined.tag)
        val messages = i.getValue("frames").jsonArray.map { it.jsonPrimitive.content.encodeToByteArray() }
        val up = messages.map(joinerLine::seal)
        val down = messages.map(helperLine::seal)
        messages.forEachIndexed { n, message ->
            assertContentEquals(message, helperLine.open(up[n]))
            assertFailsWith<JoinExchange.JoinException>("A repeated frame") { helperLine.open(up[n]) }
            assertFailsWith<JoinExchange.JoinException>("A frame sent back") { joinerLine.open(up[n]) }
            assertContentEquals(message, joinerLine.open(down[n]))
        }
        return buildJsonObject {
            put("joinerShare", joiner.share.hex())
            put("helperShare", helper.share.hex())
            put("joinerTag", joined.tag.hex())
            put("helperTag", helped.tag.hex())
            put("joinerFrames", buildJsonArray { up.forEach { add(JsonPrimitive(it.hex())) } })
            put("helperFrames", buildJsonArray { down.forEach { add(JsonPrimitive(it.hex())) } })
        }
    }

    private fun side(role: JoinExchange.Role, i: JsonObject) = JoinExchange.Side(
        role = role,
        secret = i.bytes("secret"),
        kind = JoinExchange.Secret.entries.single { it.wire == i.text("kind") },
        app = i.text("app"),
        shownBy = JoinExchange.Role.entries.single { it.wire == i.text("shownBy") },
        joinerNonce = i.bytes("joinerNonce"),
        helperNonce = i.bytes("helperNonce"),
        joinerHello = i.text("joinerHello").encodeToByteArray(),
        helperHello = i.text("helperHello").encodeToByteArray(),
        scalar = i.bytes("${role.wire}Scalar")
    )

    private fun outcome(work: () -> String): JsonPrimitive = JsonPrimitive(
        try {
            work()
        } catch (refused: JoinExchange.JoinException) {
            when (refused.failure) {
                JoinExchange.Failure.BAD_PEER_KEY -> "badPeerKey"
                JoinExchange.Failure.WRONG_CODE -> "wrongCode"
                JoinExchange.Failure.BROKEN_LINE -> "brokenLine"
            }
        }
    )

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.bytes(key: String) = text(key).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
