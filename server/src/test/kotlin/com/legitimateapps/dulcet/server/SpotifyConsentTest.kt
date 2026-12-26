package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.v1.j
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class SpotifyConsentTest {
    @Test fun `only continuing on the download page allows a download`() = runBlocking<Unit> {
        val player = "playback_backend"
        val consent = "soloist_download_consent"
        fun choice(value: String) = j("type" to "form", "step_id" to player, "entries" to listOf(j("key" to player, "value" to value, "default_value" to "soloist")))
        val terms = j("type" to "form", "step_id" to "soloist_terms", "entries" to listOf(j("key" to consent, "value" to true)))
        val sent = mutableListOf<JsonObject>()
        suspend fun show(step: JsonObject, answer: JsonObject? = null) = StreamingServices.spotifyPlayer(step, answer) {
            sent += it
            terms
        }

        for (step in listOf(choice("soloist"), terms)) {
            assertNull(show(step))
            assertNull(show(step, j("soloist_api_key" to "key")))
            assertNull(show(step, j(consent to false)))
            assertNull(show(step, j(player to "soloist")))
        }
        assertTrue(sent.isEmpty())
        show(choice("librespot"))
        assertEquals(listOf(j(player to "librespot")), sent)
        sent.clear()

        show(choice("soloist"), j())
        assertEquals(listOf(j(player to "soloist"), j(consent to true)), sent)
    }
}
