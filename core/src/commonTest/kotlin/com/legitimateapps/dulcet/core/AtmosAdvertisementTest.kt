package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Spec §29.4: a song is asked for in Atmos only from a server that advertises `dulcetAtmos` v1. */
class AtmosAdvertisementTest {
    private fun request(atmos: Boolean) = PlaybackResolveRequest(
        playbackSessionId = PlaybackSessionId("session"),
        attemptId = AttemptId("attempt"),
        itemId = ProviderItemId("server", "song"),
        sourceContainer = AudioContainer.Flac,
        supportsTranscodingExtension = false,
        deviceProfile = PlaybackDeviceProfile(
            name = "test", platform = "test", maxAudioBitrate = 1_536_000, maxTranscodingAudioBitrate = 320_000,
            directPlayProfiles = listOf(DirectPlayAudioProfile(listOf(AudioContainer.Flac), listOf("flac"), maxAudioChannels = 2)),
            transcodingProfiles = listOf(TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2)),
        ),
        legacyPreference = LegacyPlaybackPreference(format = null, maxBitRateKbps = null),
        atmos = atmos,
    )

    @Test
    fun anAdvertisingServerIsAskedForTheMixAndReadOnce() = runTest {
        var reads = 0
        val gate = AtmosAdvertisement { reads++; mapOf("dulcetAtmos" to setOf(1), "formPost" to setOf(1)) }
        assertTrue(gate.gate(request(atmos = true)).atmos)
        assertTrue(gate.gate(request(atmos = true)).atmos)
        assertEquals(1, reads, "the answer is kept")
    }

    @Test
    fun aServerWithoutTheExtensionOrVersionPlaysStereo() = runTest {
        for (extensions in listOf(emptyMap(), mapOf("dulcetAtmos" to setOf(2)), mapOf("transcodeOffset" to setOf(1)))) {
            var reads = 0
            val gate = AtmosAdvertisement { reads++; extensions }
            assertFalse(gate.gate(request(atmos = true)).atmos, "$extensions")
            assertFalse(gate.gate(request(atmos = true)).atmos, "$extensions")
            assertEquals(1, reads, "a server's no is an answer too: $extensions")
        }
    }

    @Test
    fun aFailedReadPlaysStereoAndAsksAgain() = runTest {
        var reads = 0
        val gate = AtmosAdvertisement {
            reads++
            if (reads == 1) null else mapOf("dulcetAtmos" to setOf(1))
        }
        assertFalse(gate.gate(request(atmos = true)).atmos)
        assertTrue(gate.gate(request(atmos = true)).atmos)
        assertEquals(2, reads)
        val throwing = AtmosAdvertisement { error("transport") }
        assertFalse(throwing.gate(request(atmos = true)).atmos)
    }

    @Test
    fun aStereoRequestNeverReadsTheExtensions() = runTest {
        var reads = 0
        val gate = AtmosAdvertisement { reads++; mapOf("dulcetAtmos" to setOf(1)) }
        assertFalse(gate.gate(request(atmos = false)).atmos)
        assertEquals(0, reads)
    }
}
