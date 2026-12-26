package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ArtworkFetchTest {
    @Test
    fun sendsOpaqueArtworkKeyUnchangedAndUsesOnlyFixedSizeBuckets() = runTest {
        val requests = mutableListOf<Map<String, String>>()
        val recordedJpegPrefix = RecordedArtworkResponses.VALID_JPEG_PREFIX_HEX.recordedHexBytes()
        val transport = ArtworkEndpointTransport { parameters ->
            requests += parameters
            ArtworkEndpointResponse(
                statusCode = 200,
                body = recordedJpegPrefix,
                redactedUrl = REDACTED_URL,
            )
        }
        val key = "001.0/song-scoped:opaque/key"

        ArtworkSizeBucket.entries.forEach { bucket ->
            val loaded = assertIs<ArtworkFetchResult.Loaded>(
                ArtworkFetcher(transport).fetch(request(key, bucket)),
            )
            assertContentEquals(recordedJpegPrefix, loaded.bytes)
        }

        assertEquals(
            listOf("96", "256", "512", "1024"),
            requests.map { it.getValue("size") },
        )
        assertTrue(requests.all { it.getValue("id") == key })
        assertEquals(64, recordedJpegPrefix.size)
        assertEquals(3_294, RecordedArtworkResponses.VALID_JPEG_BODY_BYTE_COUNT)
    }

    /** Dulcet Server answers an artist's stand-in with `private, max-age=300` and every lasting image with ten
     * years (`MediaApi.getCoverArt`); only the short lifetime may reach the device cache's expiry. */
    @Test
    fun aShortCacheLifetimeTravelsWithTheImageAndALastingOneDoesNot() = runTest {
        val jpeg = RecordedArtworkResponses.VALID_JPEG_PREFIX_HEX.recordedHexBytes()
        fun fetched(cacheControl: String?) = ArtworkFetcher(ArtworkEndpointTransport {
            ArtworkEndpointResponse(200, jpeg, REDACTED_URL, cacheControl)
        })
        val cases = mapOf(
            "private, max-age=300" to 300L,
            "max-age=0" to 0L,
            "private, no-cache" to 0L,
            "private, max-age=86400" to null,
            "private, max-age=315360000" to null,
            "private" to null,
            "max-age=soon" to null,
            null to null,
        )
        cases.forEach { (header, expected) ->
            val loaded = assertIs<ArtworkFetchResult.Loaded>(fetched(header).fetch(request("ar-1", ArtworkSizeBucket.Px256)))
            assertEquals(expected, loaded.freshForSeconds, "Cache-Control: $header")
            assertContentEquals(jpeg, loaded.bytes)
        }
    }

    @Test
    fun mapsRecordedJsonAndXmlCode70EnvelopesToUnavailableAtHttp200() = runTest {
        val recordedBodies = listOf(
            RecordedArtworkResponses.MISSING_JSON.encodeToByteArray(),
            RecordedArtworkResponses.MISSING_XML.encodeToByteArray(),
        )

        assertEquals(185, recordedBodies[0].size)
        assertEquals(232, recordedBodies[1].size)
        listOf(200, 500).forEach { statusCode ->
            recordedBodies.forEach { body ->
                val outcome = ArtworkFetcher(ArtworkEndpointTransport {
                    ArtworkEndpointResponse(statusCode, body, REDACTED_URL)
                }).fetch(request("missing:opaque", ArtworkSizeBucket.Px96))
                assertEquals(ArtworkFetchResult.Unavailable, outcome)
            }
        }

        val bomAndWhitespace = byteArrayOf(0x20, 0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0x0A) +
            recordedBodies[1]
        val adornedOutcome = ArtworkFetcher(ArtworkEndpointTransport {
            ArtworkEndpointResponse(200, bomAndWhitespace, REDACTED_URL)
        }).fetch(request("missing:opaque", ArtworkSizeBucket.Px96))
        assertEquals(ArtworkFetchResult.Unavailable, adornedOutcome)
    }

    @Test
    fun rejectsEverythingThatIsNeitherAnErrorEnvelopeNorARecognizedImage() = runTest {
        val unavailable = ArtworkFetcher(ArtworkEndpointTransport {
            ArtworkEndpointResponse(404, byteArrayOf(), REDACTED_URL)
        }).fetch(request("missing", ArtworkSizeBucket.Px96))
        assertEquals(ArtworkFetchResult.Unavailable, unavailable)

        val malformed = assertIs<ArtworkFetchResult.Failed>(
            ArtworkFetcher(ArtworkEndpointTransport {
                ArtworkEndpointResponse(200, byteArrayOf(), REDACTED_URL)
            }).fetch(request("empty", ArtworkSizeBucket.Px256)),
        )
        assertEquals(DomainError.Protocol.MalformedEnvelope, malformed.error)

        listOf(
            "not an image".encodeToByteArray(),
            "<html>proxy error</html>".encodeToByteArray(),
            byteArrayOf(0x01, 0x23, 0x45),
        ).forEach { body ->
            val rejected = assertIs<ArtworkFetchResult.Failed>(
                ArtworkFetcher(ArtworkEndpointTransport {
                    ArtworkEndpointResponse(200, body, REDACTED_URL)
                }).fetch(request("invalid:opaque", ArtworkSizeBucket.Px256)),
            )
            assertEquals(DomainError.Protocol.MalformedEnvelope, rejected.error)
        }
    }

    @Test
    fun positiveArtworkSignatureTableRejectsSimilarNonImages() = runTest {
        val recognized = listOf(
            "ffd8ff".recordedHexBytes(),
            "89504e470d0a1a0a".recordedHexBytes(),
            "474946383761".recordedHexBytes(),
            "474946383961".recordedHexBytes(),
            "524946460000000057454250".recordedHexBytes(),
            "49492a0008000000".recordedHexBytes(),
            "4d4d002a00000008".recordedHexBytes(),
            "424d000000000000000000000000".recordedHexBytes(),
            "000001000100".recordedHexBytes(),
            "000000186674797061766966".recordedHexBytes(),
        )
        recognized.forEachIndexed { index, body ->
            val loaded = assertIs<ArtworkFetchResult.Loaded>(
                ArtworkFetcher(ArtworkEndpointTransport {
                    ArtworkEndpointResponse(200, body, REDACTED_URL)
                }).fetch(request("signature:$index", ArtworkSizeBucket.Px256)),
            )
            assertContentEquals(body, loaded.bytes)
        }

        listOf(
            "524946460000000057415645".recordedHexBytes(),
            "00000018667479706d703432".recordedHexBytes(),
            "49492a00".recordedHexBytes(),
            "424d".recordedHexBytes(),
            "00000100".recordedHexBytes(),
        ).forEachIndexed { index, body ->
            val rejected = assertIs<ArtworkFetchResult.Failed>(
                ArtworkFetcher(ArtworkEndpointTransport {
                    ArtworkEndpointResponse(200, body, REDACTED_URL)
                }).fetch(request("not-image:$index", ArtworkSizeBucket.Px256)),
            )
            assertEquals(DomainError.Protocol.MalformedEnvelope, rejected.error)
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun busyCoversWaitTogetherEvenWhenTheBodySaysMissing() = runTest {
        val queue = ArtworkQueue(testScheduler.timeSource)
        val sent = mutableListOf<Long>()
        val fetcher = ArtworkFetcher(ArtworkEndpointTransport {
            sent += testScheduler.currentTime
            if (sent.size <= 2) {
                ArtworkEndpointResponse(if (sent.size == 1) 429 else 503,
                    RecordedArtworkResponses.MISSING_JSON.encodeToByteArray(), REDACTED_URL, retryAfter = "7")
            } else {
                ArtworkEndpointResponse(200, RecordedArtworkResponses.VALID_JPEG_PREFIX_HEX.recordedHexBytes(), REDACTED_URL)
            }
        })
        List(100) { index ->
            async {
                queue.load {
                    fetcher.fetch(request("cover-$index", ArtworkSizeBucket.Px96)).also {
                        if (it is ArtworkFetchResult.Failed) assertEquals(DomainError.Server.Busy(7.seconds), it.error)
                    }
                }
            }
        }.forEach { assertIs<ArtworkFetchResult.Loaded>(it.await()) }
        assertEquals(listOf(0L, 7_000L) + List(100) { 14_000L }, sent)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun persistentBusyCoversBackOffUntilAnAnswerAndThenStartOver() = runTest {
        val queue = ArtworkQueue(testScheduler.timeSource)
        val sent = mutableListOf<Long>()
        repeat(2) {
            queue.load {
                sent += testScheduler.currentTime
                if (sent.size == 8 || sent.size == 10) ArtworkFetchResult.Unavailable
                else ArtworkFetchResult.Failed(DomainError.Server.Busy(null))
            }
        }
        assertEquals(listOf(0L, 2L, 6L, 14L, 30L, 62L, 122L, 182L, 182L, 184L), sent.map { it / 1_000 })
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun theLastCoverLeavingRetiresItsAccountsHold() = runTest {
        val cover = request("cover", ArtworkSizeBucket.Px96)
        val busy = CompletableDeferred<Unit>()
        val fetcher = ArtworkFetcher(ArtworkEndpointTransport {
            val status = if (busy.complete(Unit)) 429 else 404
            ArtworkEndpointResponse(status, byteArrayOf(), REDACTED_URL, retryAfter = "90")
        })
        val first = async { fetcher.fetchWhenReady(cover) }
        busy.await()
        first.cancelAndJoin()
        assertEquals(ArtworkFetchResult.Unavailable, fetcher.fetchWhenReady(cover))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun cancellationStopsTheArtworkRequest() = runTest {
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        val operation = async {
            ArtworkFetcher(ArtworkEndpointTransport {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }).fetch(request("artwork:blocked", ArtworkSizeBucket.Px512))
        }

        entered.await()
        operation.cancelAndJoin()

        assertTrue(operation.isCancelled)
        assertTrue(cancelled)
    }

    @Test
    fun everyArtworkErrorPathDiscardsRawQueryCredentialsAndServerText() = runTest {
        val canaries = listOf(
            "artwork-user-canary",
            "artwork-token-canary",
            "artwork-salt-canary",
            "artwork-server-message-canary",
        )
        val request = request("artwork:opaque", ArtworkSizeBucket.Px1024).copy(
            username = canaries[0],
            password = canaries[1],
        )
        val failures = listOf<ArtworkEndpointTransport>(
            ArtworkEndpointTransport {
                ArtworkEndpointResponse(
                    500,
                    errorBody(0, canaries[3]).encodeToByteArray(),
                    REDACTED_URL,
                )
            },
            ArtworkEndpointTransport {
                throw IllegalStateException(
                    "https://music.example.invalid/rest/getCoverArt.view" +
                        "?u=${canaries[0]}&t=${canaries[1]}&s=${canaries[2]}",
                )
            },
        ).map { transport ->
            assertIs<ArtworkFetchResult.Failed>(ArtworkFetcher(transport).fetch(request)).error
        }

        val rendered = failures.flatMap { error ->
            listOf(error.toString(), error.toDiagnosticJson())
        } + request.toString()
        canaries.forEach { canary ->
            assertTrue(rendered.none { it.contains(canary) }, canary)
        }
        assertTrue(rendered.none { it.contains("?u=") || it.contains("&t=") || it.contains("&s=") })
    }

    private companion object {
        const val REDACTED_URL =
            "https://music.example.invalid/rest/getCoverArt.view?<redacted>"

        fun request(key: String, bucket: ArtworkSizeBucket) = ArtworkFetchRequest(
            providerInstanceId = "provider-instance-fixture",
            artworkKey = key,
            sizeBucket = bucket,
            normalizedBaseUrl = "https://music.example.invalid",
            username = "listener",
            password = "fixture-password",
            allowLocalHttp = false,
        )

        fun errorBody(code: Int, message: String) =
            "{\"subsonic-response\":{\"status\":\"failed\",\"version\":\"1.16.1\"," +
                "\"error\":{\"code\":$code,\"message\":\"$message\"}}}"
    }
}
