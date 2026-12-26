package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.streaming.text
import com.legitimateapps.dulcet.server.v1.j
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
}
