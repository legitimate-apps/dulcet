package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.streaming.StreamingServices
import com.legitimateapps.dulcet.server.streaming.objects
import com.legitimateapps.dulcet.server.streaming.text
import com.legitimateapps.dulcet.server.v1.j
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class SpotifyConsentTest {
    @Test fun `choosing Soloist or giving a key never allows a download`() = runBlocking<Unit> {
        val consent = "soloist_download_consent"
        val sent = mutableListOf<JsonObject>()
        suspend fun answer(form: String, values: JsonObject) = StreamingServices.spotifyPlayer(form, values) {
            sent += it
            j("type" to "form", "step_id" to "soloist_terms")
        }

        val question = assertNotNull(answer("playback_backend", j("playback_backend" to "soloist")))
        assertEquals(consent, question["entries"].objects().single().text("key"))
        val form = assertNotNull(question.text("step_id"))
        for (values in listOf(j(), j(consent to false), j(consent to "true"), j("soloist_api_key" to "key"))) {
            assertNull(answer(form, values))
            answer("soloist_terms", values)
            assertEquals(j(consent to false), sent.single())
            sent.clear()
        }

        answer(form, j(consent to true))
        assertEquals(listOf(j("playback_backend" to "soloist"), j(consent to true)), sent)
    }
}
