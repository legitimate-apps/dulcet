package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Spec §29.4 `dulcetAtmos` v1, client side. A song with a Dolby Atmos mix is asked for with
 * `rendition=atmos` on the same song id; the server sends the mix's own bytes (an MP4) and never
 * transcodes them. Where the mix is gone (error 70) the song plays in stereo instead, once, from
 * its start. A request that does not ask for Atmos never names a rendition.
 */
class AtmosPlaybackWireTest {
    @Test
    fun legacyAtmosStreamsTheMixWithOnlyTheIdAndTheRendition() = runTest {
        val transport = Transport()
        val plan = resolved(PlaybackWireClient(ACCOUNT, transport), legacyRequest(atmos = true))

        assertTrue(transport.requests.isEmpty(), "resolving an Atmos stream needs no request")
        assertEquals(PlaybackDeliveryPath.Legacy, plan.path)
        assertEquals("stream", plan.endpoint)
        assertEquals(linkedMapOf("id" to MEDIA_ID, "rendition" to "atmos"), plan.parameters)
        assertEquals(AudioContainer.Mp4, plan.expectedContainer)
        assertFalse(plan.isTranscoded(), "the mix is sent as it is, so it seeks by bytes")
        assertTrue(plan.resolutionRequest.atmos)
    }

    @Test
    fun aStreamingQualityCapNeitherTranscodesTheMixNorProbesTheSong() = runTest {
        // As Apple Music does, the Atmos switch alone decides; the person turns it off to save data.
        StreamingQuality.entries.forEach { quality ->
            val transport = Transport()
            val plan = resolved(
                PlaybackWireClient(ACCOUNT, transport),
                legacyRequest(atmos = true).withStreamingQuality(quality),
            )
            assertTrue(transport.requests.isEmpty(), "$quality: no getSong probe for the mix")
            assertEquals(linkedMapOf("id" to MEDIA_ID, "rendition" to "atmos"), plan.parameters, "$quality")
            assertEquals(AudioContainer.Mp4, plan.expectedContainer, "$quality")
        }
    }

    @Test
    fun aRequestThatDoesNotAskForAtmosNeverNamesARendition() = runTest {
        val legacy = resolved(PlaybackWireClient(ACCOUNT, Transport()), legacyRequest(atmos = false))
        assertEquals(mapOf("id" to MEDIA_ID), legacy.parameters)
        assertEquals(AudioContainer.Flac, legacy.expectedContainer)

        val capped = resolved(
            PlaybackWireClient(ACCOUNT, Transport()),
            legacyRequest(atmos = false).withStreamingQuality(StreamingQuality.Kbps256).copy(
                legacyPreference = LegacyPlaybackPreference(AudioContainer.Mp3, 256),
            ),
        )
        assertFalse("rendition" in capped.parameters)

        val transport = Transport(posts = ArrayDeque(listOf(directDecision(container = "flac", rendition = null))))
        val extension = resolved(PlaybackWireClient(ACCOUNT, transport), extensionRequest(atmos = false))
        assertEquals(mapOf("id" to MEDIA_ID), extension.parameters)
        val body = Json.parseToJsonElement(transport.requests.single().jsonBody!!).jsonObject
        assertFalse("atmos" in body, "a profile that does not ask for Atmos does not mention it")
    }

    @Test
    fun theExtensionProfileAsksForAtmosAndADirectAtmosDecisionStreamsTheMix() = runTest {
        val transport = Transport(posts = ArrayDeque(listOf(directDecision(container = "mp4", rendition = "atmos"))))
        val plan = resolved(PlaybackWireClient(ACCOUNT, transport), extensionRequest(atmos = true))

        val body = Json.parseToJsonElement(transport.requests.single().jsonBody!!).jsonObject
        assertTrue(body.getValue("atmos").jsonPrimitive.boolean)
        assertEquals(PlaybackDeliveryPath.ExtensionDirect, plan.path)
        assertEquals("stream", plan.endpoint)
        assertEquals(linkedMapOf("id" to MEDIA_ID, "rendition" to "atmos"), plan.parameters)
        assertEquals(AudioContainer.Mp4, plan.expectedContainer)
    }

    @Test
    fun anAtmosRequestTheServerAnswersInStereoStreamsTheDefaultRendition() = runTest {
        val transport = Transport(posts = ArrayDeque(listOf(directDecision(container = "flac", rendition = null))))
        val plan = resolved(PlaybackWireClient(ACCOUNT, transport), extensionRequest(atmos = true))

        assertEquals(mapOf("id" to MEDIA_ID), plan.parameters)
        assertEquals(AudioContainer.Flac, plan.expectedContainer)
    }

    @Test
    fun anUnknownRenditionIsAMalformedDecisionNeverTheDefaultStream() = runTest {
        val transport = Transport(posts = ArrayDeque(listOf(directDecision(container = "mp4", rendition = "spatial"))))
        val failed = assertIs<PlaybackResolutionResult.Failed>(
            PlaybackWireClient(ACCOUNT, transport).resolve(extensionRequest(atmos = true)),
        )
        assertEquals(DomainError.Protocol.MalformedEnvelope, failed.error)
    }

    @Test
    fun aMissingMixPlaysTheSongInStereoOnceWithANewAttemptInTheSameSession() = runTest {
        val transport = Transport(gets = ArrayDeque(listOf(notFound(), audio(FLAC_BYTES, "audio/flac"))))
        val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })
        val plan = resolved(client, legacyRequest(atmos = true))

        val loaded = assertIs<PlaybackLoadResult.Audio>(client.load(plan))

        assertEquals(
            listOf(
                linkedMapOf("id" to MEDIA_ID, "rendition" to "atmos"),
                mapOf("id" to MEDIA_ID),
            ),
            transport.requests.map(Request::parameters),
        )
        assertEquals(SESSION, loaded.plan.playbackSessionId)
        assertEquals(SECOND_ATTEMPT, loaded.plan.attemptId)
        assertEquals(mapOf("id" to MEDIA_ID), loaded.plan.parameters, "later ranges use the stereo plan")
        assertEquals(AudioContainer.Flac, loaded.plan.expectedContainer)
        assertFalse(loaded.plan.resolutionRequest.atmos)
        assertTrue(loaded.bytes.contentEquals(FLAC_BYTES))
    }

    @Test
    fun theStereoSongAMissingMixFallsBackToKeepsTheStreamingQualityCap() = runTest {
        val transport = Transport(
            gets = ArrayDeque(listOf(notFound(), notFound(), audio("ID3\u0004".encodeToByteArray(), "audio/mpeg"))),
        )
        val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })
        val plan = resolved(client, legacyRequest(atmos = true).withStreamingQuality(StreamingQuality.Kbps256))

        val loaded = assertIs<PlaybackLoadResult.Audio>(client.load(plan))

        assertEquals(listOf("stream", "getSong", "stream"), transport.requests.map(Request::endpoint))
        assertEquals(
            mapOf("id" to MEDIA_ID, "format" to "mp3", "maxBitRate" to "256"),
            transport.requests[2].parameters,
            "an unreadable bitrate keeps the cap, so the stereo song is capped",
        )
        assertEquals(AudioContainer.Mp3, loaded.plan.expectedContainer)
    }

    @Test
    fun aMissingMixAtTheStartOfARangedReadAlsoFallsBack() = runTest {
        val transport = Transport(gets = ArrayDeque(listOf(notFound(), audio(FLAC_BYTES, "audio/flac"))))
        val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })
        val plan = resolved(client, legacyRequest(atmos = true))

        val loaded = assertIs<PlaybackLoadResult.Audio>(client.load(plan, range = PlaybackByteRange(0, 1)))

        assertEquals(2, transport.requests.size)
        assertEquals("bytes=0-1", transport.requests[1].options.range, "the stereo read keeps the range")
        assertEquals(mapOf("id" to MEDIA_ID), loaded.plan.parameters)
    }

    @Test
    fun aMissingMixPartWayThroughTheSongIsAFailureNeverStereoBytesSplicedIn() = runTest {
        val transport = Transport(gets = ArrayDeque(listOf(notFound())))
        val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })
        val plan = resolved(client, legacyRequest(atmos = true))

        val failed = assertIs<PlaybackLoadResult.Failed>(
            client.load(plan, range = PlaybackByteRange(1_048_576, null)),
        )

        assertEquals(1, transport.requests.size)
        assertEquals(DomainError.Server.Known(70), failed.error)
    }

    @Test
    fun theStereoFallbackHappensAtMostOnce() = runTest {
        val transport = Transport(gets = ArrayDeque(listOf(notFound(), notFound())))
        val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })

        val failed = assertIs<PlaybackLoadResult.Failed>(client.load(resolved(client, legacyRequest(atmos = true))))

        assertEquals(2, transport.requests.size)
        assertEquals(DomainError.Server.Known(70), failed.error)
    }

    @Test
    fun otherFailuresOfTheMixAreNotTurnedIntoStereo() = runTest {
        listOf(
            response(503, "busy".encodeToByteArray(), "text/plain"),
            envelopeError(50),
        ).forEach { refusal ->
            val transport = Transport(gets = ArrayDeque(listOf(refusal)))
            val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })

            val failed = assertIs<PlaybackLoadResult.Failed>(client.load(resolved(client, legacyRequest(atmos = true))))

            assertEquals(1, transport.requests.size, "only error 70 means the mix is gone")
            assertNotEquals(DomainError.Server.Known(70), failed.error)
        }
    }

    @Test
    fun aStereoSongThatIsNotFoundIsNotRetried() = runTest {
        val transport = Transport(gets = ArrayDeque(listOf(notFound())))
        val client = PlaybackWireClient(ACCOUNT, transport, attemptIdSource = PlaybackAttemptIdSource { SECOND_ATTEMPT })

        assertIs<PlaybackLoadResult.Failed>(client.load(resolved(client, legacyRequest(atmos = false))))

        assertEquals(1, transport.requests.size)
    }

    @Test
    fun routeRecoveryOfTheMixResumesByBytesAndAsksForNoOffset() = runTest {
        val transport = Transport()
        val plan = assertIs<PlaybackResolutionResult.Resolved>(
            PlaybackWireClient(ACCOUNT, transport).resolveForRouteRecovery(legacyRequest(atmos = true), 37.seconds),
        ).plan

        assertTrue(transport.requests.isEmpty(), "no extension probe: the mix is byte-seekable")
        assertEquals(linkedMapOf("id" to MEDIA_ID, "rendition" to "atmos"), plan.parameters)
        assertEquals(null, plan.resolutionRequest.legacyTimeOffset)
    }

    @Test
    fun anAtmosPlanStillRendersNoIdOrCredential() = runTest {
        val request = legacyRequest(atmos = true)
        val plan = resolved(PlaybackWireClient(ACCOUNT, Transport()), request)
        val rendered = listOf(request, plan, plan.transcode).joinToString("\n")
        listOf(MEDIA_ID, "wire-user-canary", "wire-password-canary").forEach { canary ->
            assertFalse(rendered.contains(canary), canary)
        }
    }

    @Test
    fun aFailedEnvelopeFromTheExtensionReadIsAskedAgainNextTime() = runTest {
        val transport = Transport(gets = ArrayDeque(listOf(envelopeError(0), extensions("dulcetAtmos"))))
        val client = PlaybackWireClient(ACCOUNT, transport)
        val gate = AtmosAdvertisement { client.readOpenSubsonicExtensionsOrNull() }
        assertFalse(gate.gate(legacyRequest(atmos = true)).atmos, "that song plays stereo")
        assertTrue(gate.gate(legacyRequest(atmos = true)).atmos, "the next one asks again and gets the mix")
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun aMissingEndpointOrAListWithoutTheExtensionIsRemembered() = runTest {
        for (answer in listOf(response(404, ByteArray(0), "text/plain"), extensions("formPost"))) {
            val transport = Transport(gets = ArrayDeque(listOf(answer)))
            val client = PlaybackWireClient(ACCOUNT, transport)
            val gate = AtmosAdvertisement { client.readOpenSubsonicExtensionsOrNull() }
            assertFalse(gate.gate(legacyRequest(atmos = true)).atmos)
            assertFalse(gate.gate(legacyRequest(atmos = true)).atmos)
            assertEquals(1, transport.requests.size, "read once")
        }
    }

    private fun extensions(name: String) = response(
        200,
        """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true,"openSubsonicExtensions":[{"name":"$name","versions":[1]}]}}""".encodeToByteArray(),
        "application/json",
    )

    private suspend fun resolved(client: PlaybackWireClient, request: PlaybackResolveRequest): RemotePlaybackWirePlan =
        assertIs<PlaybackResolutionResult.Resolved>(client.resolve(request)).plan

    private fun legacyRequest(atmos: Boolean) = baseRequest(atmos).copy(supportsTranscodingExtension = false)

    private fun extensionRequest(atmos: Boolean) = baseRequest(atmos)

    private fun baseRequest(atmos: Boolean) = PlaybackResolveRequest(
        playbackSessionId = SESSION,
        attemptId = FIRST_ATTEMPT,
        itemId = ProviderItemId(PROVIDER_ID, MEDIA_ID),
        sourceContainer = AudioContainer.Flac,
        supportsTranscodingExtension = true,
        deviceProfile = PlaybackDeviceProfile(
            name = "Dulcet Test",
            platform = "JVM",
            maxAudioBitrate = 1_536_000,
            maxTranscodingAudioBitrate = 320_000,
            directPlayProfiles = listOf(
                DirectPlayAudioProfile(
                    containers = listOf(AudioContainer.Flac, AudioContainer.Mp4),
                    audioCodecs = listOf("flac", "aac", "eac3"),
                    maxAudioChannels = 8,
                ),
            ),
            transcodingProfiles = listOf(TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2)),
        ),
        legacyPreference = LegacyPlaybackPreference(null, null),
        atmos = atmos,
    )

    private fun directDecision(container: String, rendition: String?): AuthenticatedEndpointResponse {
        val renditionField = rendition?.let { "\"rendition\":\"$it\"," } ?: ""
        val body = """
            {"subsonic-response":{"status":"ok","transcodeDecision":{
              "canDirectPlay":true,"canTranscode":false,$renditionField
              "transcodeReason":[],"sourceStream":{"container":"$container","protocol":"http"}
            }}}
        """.trimIndent()
        return response(200, body.encodeToByteArray(), "application/json")
    }

    private fun notFound() = envelopeError(70)

    private fun envelopeError(code: Int) = response(
        200,
        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"x"}}}""".encodeToByteArray(),
        "application/json",
    )

    private fun audio(bytes: ByteArray, contentType: String) = response(200, bytes, contentType)

    private fun response(statusCode: Int, body: ByteArray, contentType: String): AuthenticatedEndpointResponse =
        AuthenticatedEndpointResponse(
            statusCode = statusCode,
            body = body,
            redactedUrl = "https://music.invalid:443/rest/stream.view?<redacted>",
            headers = AuthenticatedEndpointResponseHeaders(
                contentType = contentType,
                contentLength = PlaybackContentLength.Exact(body.size.toLong()),
                retryAfter = null,
                acceptRanges = null,
                contentRange = null,
            ),
            requestTrace = RequestTrace.observed(
                endpoint = "stream",
                method = "GET",
                redactedUrl = "https://music.invalid:443/rest/stream.view?<redacted>",
                authenticationLocation = AuthenticationLocation.Query,
                queryAuthenticationParameters = emptySet(),
                formAuthenticationParameters = emptySet(),
                channels = emptySet(),
                requestedProtocolVersion = "1.16.1",
                saltFingerprint = "fixture",
            ),
        )

    private class Transport(
        val posts: ArrayDeque<AuthenticatedEndpointResponse> = ArrayDeque(),
        val gets: ArrayDeque<AuthenticatedEndpointResponse> = ArrayDeque(),
    ) : PlaybackEndpointTransport {
        val requests = mutableListOf<Request>()

        override suspend fun get(
            endpoint: String,
            parameters: Map<String, String>,
            options: AuthenticatedEndpointRequestOptions,
        ): AuthenticatedEndpointResponse {
            requests += Request("GET", endpoint, parameters, null, options)
            return gets.removeFirst()
        }

        override suspend fun postJson(
            endpoint: String,
            parameters: Map<String, String>,
            jsonBody: String,
        ): AuthenticatedEndpointResponse {
            requests += Request("POST", endpoint, parameters, jsonBody, AuthenticatedEndpointRequestOptions())
            return posts.removeFirst()
        }

        override fun close() = Unit
    }

    private data class Request(
        val method: String,
        val endpoint: String,
        val parameters: Map<String, String>,
        val jsonBody: String?,
        val options: AuthenticatedEndpointRequestOptions,
    )

    private companion object {
        const val PROVIDER_ID = "provider:atmos-wire"
        const val MEDIA_ID = "opaque-song-id:atmos-not-an-integer"
        val FLAC_BYTES = "fLaC\u0000\u0000\u0000\u0022stereo".encodeToByteArray()
        val SESSION = PlaybackSessionId("session:atmos")
        val FIRST_ATTEMPT = AttemptId("attempt:atmos-first")
        val SECOND_ATTEMPT = AttemptId("attempt:atmos-second")
        val ACCOUNT = PlaybackEndpointAccount(
            PROVIDER_ID,
            "https://music.invalid",
            "wire-user-canary",
            "wire-password-canary",
            false,
        )
    }
}
