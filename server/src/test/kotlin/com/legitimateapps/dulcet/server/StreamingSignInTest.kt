package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.streaming.objects
import com.legitimateapps.dulcet.server.streaming.text
import com.legitimateapps.dulcet.server.v1.j
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class StreamingSignInTest {
    private fun signIn(block: suspend StreamingServices.(FakeMusicAssistant, String) -> Unit) = runBlocking {
        val root = createTempDirectory("sign-in")
        try {
            FakeMusicAssistant().use { assistant ->
                val config = Config(root, root, 0, "127.0.0.1", Fixtures.ffmpeg, Fixtures.ffprobe, null, musicAssistant = assistant.settings)
                Db.temporary().use { db -> ServerContext(config, db).use { ctx ->
                    val user = ctx.users.create("listener", "password", false)
                    assistant.connect(ctx)
                    ctx.serviceSongs.services!!.block(assistant, user.id)
                } }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `cancel stops answers and reaches the service when it comes back`() = signIn { assistant, user ->
        val aborted = CompletableDeferred<String>()
        var away = true
        var submitted = false
        assistant.setup = { command, args ->
            when (command) {
                "config/providers/setup" -> 200 to j("flow_id" to "first", "type" to "progress").toString()
                "config/flows/abort" -> if (away) { away = false; 500 to "{}" } else {
                    aborted.complete(args.text("flow_id")!!)
                    200 to "null"
                }
                "config/flows/submit" -> { submitted = true; 400 to "{}" }
                else -> null
            }
        }
        connect(user, "tidal", "")
        cancel(user, "first")
        assertEquals("failed", answer(user, "first", j(), "").text("type"))
        assertFalse(submitted)
        assertEquals("first", withTimeout(5_000) { aborted.await() })
    }

    @Test fun `leaving before the first reply still closes the sign-in`() = signIn { assistant, user ->
        val started = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val aborted = CompletableDeferred<String>()
        assistant.setup = { command, args ->
            when (command) {
                "config/providers/setup" -> {
                    started.complete(Unit)
                    runBlocking { withTimeout(5_000) { reply.await() } }
                    200 to j("flow_id" to "late", "type" to "progress").toString()
                }
                "config/flows/abort" -> { aborted.complete(args.text("flow_id")!!); 200 to "null" }
                else -> null
            }
        }
        coroutineScope {
            val request = launch { connect(user, "tidal", "") }
            withTimeout(5_000) { started.await() }
            request.cancel()
            reply.complete(Unit)
        }
        assertEquals("late", withTimeout(5_000) { aborted.await() })
    }

    @Test fun `finish waits for the new connection itself to work`() = signIn { assistant, user ->
        var made = false
        var status = "error"
        var available = false
        fun source(id: String, state: String) = j("instance_id" to id, "domain" to "tidal", "type" to "music",
            "enabled" to true, "status" to state, "access" to j("owner" to "member"))
        assistant.setup = { command, _ ->
            when (command) {
                "config/providers/setup" -> { made = true; 200 to j("flow_id" to "new", "type" to "finish", "result" to j("instance_id" to "mine")).toString() }
                "config/providers" -> if (!made) null else 200 to listOf(source("other", "loaded"), source("mine", status)).toString()
                "providers" -> 200 to listOf(j("instance_id" to "other", "available" to true), j("instance_id" to "mine", "available" to available)).toString()
                else -> null
            }
        }
        assertEquals("wait", connect(user, "tidal", "").text("type"))
        status = "loaded"
        assertEquals("wait", step(user, "new", "").text("type"))
        available = true
        assertEquals("done", step(user, "new", "").text("type"))
    }

    @Test fun `a second device replaces the first even when it connects a different service`() = signIn { assistant, user ->
        val aborted = CompletableDeferred<String>()
        assistant.setup = { command, args ->
            when (command) {
                "config/providers/setup" -> 200 to j("flow_id" to args.text("provider_domain"), "type" to "progress").toString()
                "config/flows/abort" -> { aborted.complete(args.text("flow_id")!!); 200 to "null" }
                else -> null
            }
        }
        connect(user, "tidal", "")
        assertEquals("wait", connect(user, "qobuz", "").text("type"))
        assertEquals("replaced", step(user, "tidal", "").text("reason"))
        assertEquals("tidal", withTimeout(5_000) { aborted.await() })
    }

    @Test fun `only a yes from this download page gives consent once`() = signIn { assistant, user ->
        val player = "playback_backend"
        val consent = "soloist_download_consent"
        val choice = j("type" to "form", "step_id" to player, "entries" to listOf(j("key" to player, "value" to "soloist")))
        val terms = j("type" to "form", "step_id" to "soloist_terms", "entries" to listOf(j("key" to consent, "value" to true)))
        val sent = mutableListOf<JsonObject>()
        var form = choice
        assistant.setup = { command, args ->
            when (command) {
                "config/providers/setup" -> 200 to j("flow_id" to "one", "type" to "external", "step_id" to "authenticate").toString()
                "config/flows/get" -> 200 to form.toString()
                "config/flows/submit" -> {
                    val values = args.getValue("values") as JsonObject
                    sent += values
                    form = if (player in values) terms else choice
                    200 to form.toString()
                }
                else -> null
            }
        }
        fun key(page: JsonObject) = page["fields"].objects().single().text("key")!!
        connect(user, "spotify", "")
        val first = key(answer(user, "one", j(), ""))
        assertEquals(first, key(step(user, "one", "")))
        for (old in listOf(j(), j(consent to true), j(first to false), j(first to "true"), j("other" to true))) {
            answer(user, "one", old, "")
        }
        assertTrue(sent.isEmpty())
        val next = key(answer(user, "one", j(first to true), ""))
        assertNotEquals(first, next)
        answer(user, "one", j(first to true), "")
        assertEquals(listOf(j(player to "soloist"), j(consent to true)), sent)
    }

    @Test fun `a refused sign-in keeps its reason and closes the form`() = signIn { assistant, user ->
        val aborted = CompletableDeferred<String>()
        assistant.setup = { command, args ->
            when (command) {
                "config/providers/setup" -> 200 to j("flow_id" to "refused", "type" to "progress").toString()
                "config/flows/submit" -> 400 to j("error_code" to 6).toString()
                "config/flows/abort" -> { aborted.complete(args.text("flow_id")!!); 200 to "null" }
                else -> null
            }
        }
        connect(user, "qobuz", "")
        assertEquals("sign-in-refused", answer(user, "refused", j(), "").text("reason"))
        assertEquals("refused", withTimeout(5_000) { aborted.await() })
    }
}
