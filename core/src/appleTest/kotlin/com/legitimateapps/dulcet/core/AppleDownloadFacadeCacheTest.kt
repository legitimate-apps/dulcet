package com.legitimateapps.dulcet.core

import app.cash.sqldelight.db.QueryResult
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.Foundation.NSFileManager
import platform.Foundation.NSMutableData
import platform.Foundation.NSUUID
import platform.posix.memcpy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The exported bridge must supply local-file validation metadata as well as the original bytes. */
@OptIn(ExperimentalForeignApi::class)
class AppleDownloadFacadeCacheTest {
    @Test
    fun aLocalNameNeedsNoResolutionToLeaveAWake() {
        fixtureWithName("http://music.local") { client, _ ->
            assertEquals("http://music.local/.well-known/dulcet", client.serverCheckAddress)
        }
    }

    @Test
    fun aServerOutageHoldsEvenTheNextSongWithoutUsingAnyTries() = fixture { client ->
        assertTrue(client.enqueueOriginalDownload("first", AudioContainer.Mp3, 1000, 1, 1, downloadNow = true))
        val id = client.meteredDownloadIdentifiers().single()
        assertTrue(client.enqueueOriginalDownload("second", AudioContainer.Mp3, 1000, 1, 1, downloadNow = false))
        client.identityValidator = { DomainError.Protocol.NotASubsonicServer }
        runBlocking { assertEquals(DomainError.Protocol.NotASubsonicServer, client.validateServerIdentity()) }
        assertTrue(client.serverNotBefore > 0)
        assertEquals(client.serverNotBefore, client.nextDownloadWork())
        client.checkServerNow()
        assertEquals(0L, client.nextDownloadWork())
        assertTrue(client.canCheckOnCellular(allowAll = false, boundary = 0))
        for (status in listOf(500, 502, 503, 504, 429)) {
            client.checkServerNow()
            assertEquals("queued", client.finishDownload(id, status, "application/json", -1, -1, 2).state)
            assertTrue(client.nextDownloadWork() > 0)
        }
        val wait = client.nextDownloadWork()
        assertEquals(wait, client.recordServerAway(id, null, null, 0, 3).retryNotBeforeWallClock)
        assertEquals(0L, client.retryAttemptCount("first"))
        assertEquals(0L, client.retryAttemptCount("second"))
        client.finishDownload(id, 503, "application/json", -1, 60_000, 4)
        val minimum = client.requestedNotBefore
        client.checkServerNow()
        assertTrue(minimum > 0)
        assertEquals(minimum, client.nextDownloadWork())
    }

    @Test
    fun theOnlySongLeftIsAskedForLessAndLessAndStopsInTheEnd() = fixture { client ->
        var now = 1_000L
        client.clock = { now }
        client.identityValidator = { null }
        assertTrue(client.enqueueOriginalDownload("broken", AudioContainer.Wav, 1, 1, 1, true))
        val id = client.meteredDownloadIdentifiers().single()
        val waits = mutableListOf<Long>()
        while (!client.status("broken").retryExhausted && waits.size < 100) {
            now = maxOf(now, client.serverNotBefore)
            runBlocking { assertNull(client.validateServerIdentity()) }
            client.finishDownload(id, 500, "application/json", -1, -1, now)
            waits += (client.serverNotBefore - now).coerceAtLeast(0)
        }
        assertEquals(listOf(5L, 10, 20, 40, 80, 160, 320, 640, 900, 0).map { it * 1000 }, waits.take(10))
        assertEquals(50, waits.size)
    }

    @Test
    fun unusableAnswersSpendATryOnceTheServerWaitsAreOver() = fixture { client ->
        client.clock = { 1_000L }
        client.identityValidator = { null }
        assertTrue(client.enqueueOriginalDownload("broken", AudioContainer.Wav, 1, 1, 1, true))
        val id = client.meteredDownloadIdentifiers().single()
        val file = assertNotNull(client.fileTarget(id).temporaryFilePath).toPath()
        FileSystem.SYSTEM.createDirectories(assertNotNull(file.parent))
        for ((status, body) in listOf(302 to "", 200 to "<html>error</html>", 200 to """{"subsonic-response":{""")) {
            client.restoreServerWait(9, 1_000, 0, songsFail = true)
            runBlocking { assertNull(client.validateServerIdentity()) }
            FileSystem.SYSTEM.write(file) { writeUtf8(body) }
            assertEquals("interrupted", client.finishDownload(id, status, "text/html", -1, -1, 1_000).state)
        }
        assertEquals(3L, client.retryAttemptCount("broken"))
    }

    @Test
    fun aDulcetDownloadRefusalPausesTheQueueWithoutLosingTheSong() = fixtureWithName { client, name ->
        assertTrue(AppleMediaBindingClient.acceptServerIdentity(name, "provider:cache-bridge", ServerIdentityPolicy.identity("Dulcet")))
        assertTrue(client.enqueueOriginalDownload("song", AudioContainer.Wav, 1, 1, 1, true))
        val id = client.meteredDownloadIdentifiers().single()
        val file = assertNotNull(client.fileTarget(id).temporaryFilePath).toPath()
        FileSystem.SYSTEM.createDirectories(assertNotNull(file.parent))
        val body = """{"subsonic-response":{"status":"failed","error":{"code":50,"message":"Forbidden"}}}"""
        FileSystem.SYSTEM.write(file) { writeUtf8(body) }
        assertEquals("queued", client.finishDownload(id, 200, "application/json", body.length.toLong(), -1, 2).state)
        assertFalse(client.canDownload)
        assertEquals(0L, client.retryAttemptCount("song"))
        client.rememberDownloadAccess(true)
        assertTrue(client.nextDownloadWork() < Long.MAX_VALUE)
    }

    @Test
    fun repeatedServerErrorsBelongToTheSongWhenAnotherSongArrives() = fixture { client ->
        var now = 1_000L
        client.clock = { now }
        assertTrue(client.enqueueOriginalDownload("broken", AudioContainer.Wav, 1, 1, 1, true))
        val id = client.meteredDownloadIdentifiers().single()
        client.finishDownload(id, 500, "application/json", -1, -1, 2)
        assertTrue(client.enqueueOriginalDownload("partial", AudioContainer.Wav, 1, 1, 2, true))
        val partial = client.meteredDownloadIdentifiers().single { it != id }
        val data = byteArrayOf(1).toData()
        client.recordServerAway(partial, data, null, 10, 2)
        assertEquals(0L, client.retryAttemptCount("partial"))
        now = client.serverNotBefore
        client.identityValidator = { null }
        runBlocking { assertNull(client.validateServerIdentity()) }
        assertEquals(0L, client.retryAttemptCount("broken"))
        assertTrue(client.enqueueOriginalDownload("good", AudioContainer.Wav, 1, 1, 3, true))
        val good = client.meteredDownloadIdentifiers().single { it != id && it != partial }
        val file = assertNotNull(client.fileTarget(good).temporaryFilePath).toPath()
        FileSystem.SYSTEM.createDirectories(assertNotNull(file.parent))
        FileSystem.SYSTEM.write(file) { write(waveAudio()) }
        assertEquals("downloaded", client.finishDownload(good, 200, "audio/wav", 60, -1, 4).state)
        client.finishDownload(id, 500, "application/json", -1, -1, 5)
        assertEquals(1L, client.retryAttemptCount("broken"))
        client.recordServerAway(partial, data, null, 10, 5)
        assertEquals(1L, client.retryAttemptCount("partial"))
        assertTrue(client.serverNotBefore <= now)
    }

    @Test
    fun aSongThatNeverSendsAByteStopsInTheEndAndSomebodyWhoAsksNeedNotWait() = fixture { client ->
        var now = 1_000L
        client.clock = { now }
        client.identityValidator = { null }
        assertTrue(client.enqueueOriginalDownload("silent", AudioContainer.Wav, 1, 1, 1, true))
        val id = client.meteredDownloadIdentifiers().single()
        repeat(9) {
            now = client.serverNotBefore.coerceAtLeast(now)
            client.recordServerAway(id, null, null, 0, now)
        }
        assertEquals(0L, client.retryAttemptCount("silent"))
        client.checkServerNow()
        assertTrue(client.serverNotBefore > now)
        client.tryNow()
        assertTrue(client.serverNotBefore <= now)
        client.recordServerAway(id, null, null, 0, now)
        assertEquals(1L, client.retryAttemptCount("silent"))
        val turn = client.nextDownloadWork()
        assertFalse(client.canCheckOnCellular(allowAll = false, boundary = now))
        assertTrue(client.canCheckOnCellular(allowAll = false, boundary = turn))
    }

    @Test
    fun aServerReturnGivesOneRoundEvenWhenTheNextChecksAlsoSucceed() = fixture { client ->
        assertTrue(client.enqueueOriginalDownload("broken", AudioContainer.Mp3, 1000, 1, 1, downloadNow = true))
        val id = client.meteredDownloadIdentifiers().single()
        fun exhaust() {
            repeat(5) { client.finishDownload(id, 404, "application/json", -1, -1, 2) }
            assertTrue(client.status("broken").retryExhausted)
        }
        exhaust()
        assertFalse(client.canCheckOnCellular(allowAll = false, boundary = 0))
        client.identityValidator = { DomainError.Transport.Timeout }
        runBlocking { assertEquals(DomainError.Transport.Timeout, client.validateServerIdentity()) }
        client.checkServerNow()
        client.identityValidator = { null }
        runBlocking { assertNull(client.validateServerIdentity()) }
        assertEquals(0L, client.retryAttemptCount("broken"))
        exhaust()
        runBlocking { assertNull(client.validateServerIdentity()) }
        assertTrue(client.status("broken").retryExhausted)
    }

    @Test
    fun anEnrolledDownloadResumesFromItsLatestCut() = fixture { client ->
        val anchor = OwnershipAnchor("provider:cache-bridge", "https://music.invalid", "fixture", "fixture")
        val route = anchor.normalizedBaseUrl
        ConnectionRouteRegistry.publish(anchor, RouteLease(route, "fixture", "fixture", 1, 1))
        try {
            assertTrue(client.connectionsEnrolled)
            assertTrue(client.enqueueOriginalDownload("song", AudioContainer.Mp3, 1000, 1, 1, downloadNow = true))
            val id = client.meteredDownloadIdentifiers().single()
            val latest = byteArrayOf(4, 5, 6).toData()
            assertNull(client.recordResumeData(id, byteArrayOf(1, 2, 3).toData(), route, 10, 2).errorKind)
            assertNull(client.recordResumeData(id, latest, route, 20, 3).errorKind)
            val resume = client.resumeData(id, route, 4)
            assertFalse(resume.restartFromZero)
            assertEquals(latest, resume.data)
        } finally {
            ConnectionRouteRegistry.forget(anchor.accountId)
        }
    }

    @Test
    fun enrolledSafeRestartClearsOpaqueDataWithoutRequeueingTheActiveWriter() = fixtureWithName { client, name ->
        val anchor = OwnershipAnchor("provider:cache-bridge", "https://music.invalid", "fixture", "fixture")
        val store = DulcetDriverFactory(name).openDulcetDatabase()
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "dulcet-resume-state-${NSUUID().UUIDString}"
        try {
            val policy = DownloadPolicyEngine(store.database, DownloadFileStore(root.toString(), FileSystem.SYSTEM))
            policy.bindMedia(DownloadMediaBinding(anchor.accountId, anchor.normalizedBaseUrl, anchor.username))
            policy.reconcile(emptyList(), mapOf(anchor.accountId to 1L))
            val row = policy.enqueue(DownloadRequest(DownloadIdentity(anchor.accountId, "fixture-track", DownloadIdentity.ORIGINAL_PROFILE),
                AudioContainer.Mp3, null, DownloadServerSnapshot(null, null), 1, 1))
            policy.schedule(DownloadSchedulingContext(anchor.accountId, 1, Long.MAX_VALUE, 1, ActiveTranscodeCounts()))
            assertEquals(DownloadState.Downloading, policy.record(row.downloadId)?.state)
            policy.recordResumeData(row.downloadId, byteArrayOf(1, 2, 3), 1)
            ConnectionRouteRegistry.publish(anchor, RouteLease(anchor.normalizedBaseUrl, "fixture", "fixture", 1, 1))
            val restart = client.resumeData(row.downloadId.value, anchor.normalizedBaseUrl, 2)
            assertNull(restart.errorKind); assertNull(restart.data); assertTrue(restart.restartFromZero)
            assertNull(policy.record(row.downloadId)?.platformResumeData)
            assertEquals(DownloadState.Downloading, policy.record(row.downloadId)?.state,
                "A safe restart still owns the one active writer; Queued would permit another task")
        } finally {
            ConnectionRouteRegistry.forget(anchor.accountId)
            store.close(); FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun matchingExplicitAcceptanceKeepsAuthorityButDifferentLineageRetiresOldCaptures() = fixtureWithName { _, name ->
        val provider = "provider:cache-bridge"
        val first = ServerIdentityPolicy.identity("navidrome", "first")
        val second = ServerIdentityPolicy.identity("dulcet", "second")
        assertTrue(AppleMediaBindingClient.acceptServerIdentity(name, provider, first))
        val old = AppleLibraryReaderIdentityAuthorization.capture(name, provider)
        val token = assertNotNull(old.currentToken())
        assertTrue(AppleMediaBindingClient.acceptServerIdentity(name, provider, first))
        assertEquals(token, old.currentToken(), "Matching acceptance/version probes preserve issued work")
        assertTrue(AppleMediaBindingClient.acceptServerIdentity(name, provider, second))
        assertNull(old.currentToken(), "Explicit different lineage must revoke even without prior rejection")
        val current = AppleLibraryReaderIdentityAuthorization.capture(name, provider)
        assertNotNull(current.currentToken())
        assertTrue(AppleMediaBindingClient.seedServerIdentity(name, provider, first))
        assertEquals(second, AppleMediaBindingClient.acceptedServerIdentity(name, provider))
        assertNotNull(current.currentToken(), "Saved metadata cannot change accepted lineage or authority")
        assertNull(old.currentToken(), "Seeding cannot reopen an old lifetime")
    }

    @Test
    fun downloadDetectedReplacementSynchronouslyRevokesHeldSenderAndOldLifetimes() = fixtureWithName { client, name ->
        runBlocking {
            val authority = AppleLibraryReaderIdentityAuthorization.capture(name, "provider:cache-bridge")
            val released = CompletableDeferred<Unit>()
            var sends = 0
            val sender = ScrobbleEndpointSender(object : ScrobbleEndpointTransport {
                override suspend fun extensions() = error("No playlist discovery expected")
                override suspend fun request(parameters: Map<String, String>): AuthenticatedEndpointResponse {
                    sends++
                    released.await()
                    val body = """{"subsonic-response":{"status":"ok"}}""".encodeToByteArray()
                    val url = "https://music.invalid/rest/scrobble.view?<redacted>"
                    return AuthenticatedEndpointResponse(200, body, url,
                        AuthenticatedEndpointResponseHeaders("application/json", PlaybackContentLength.Exact(body.size.toLong()), null, null, null),
                        RequestTrace.observed(endpoint = "scrobble", method = "GET", redactedUrl = url,
                            authenticationLocation = AuthenticationLocation.Query, queryAuthenticationParameters = emptySet(),
                            formAuthenticationParameters = emptySet(), channels = emptySet(), requestedProtocolVersion = "1.16.1", saltFingerprint = "fixture"))
                }
            }, identityAuthorization = authority::currentToken)
            val event = RecordedPlaybackEvent.SubmittedPlay(ProviderItemId("provider:cache-bridge", "song"), PlaybackWallClockTime(1L), null)
            try {
                val pending = async(start = CoroutineStart.UNDISPATCHED) { sender.send(ScrobbleEndpointRequest(event)) }
                assertEquals(1, sends, "The actual sender request must be held after issuing")
                client.identityValidator = { DomainError.Protocol.ServerIdentityChanged }
                assertEquals(DomainError.Protocol.ServerIdentityChanged, client.validateServerIdentity())
                assertNull(authority.currentToken(), "Download detection must revoke before any Swift completion")
                assertTrue(AppleMediaBindingClient.acceptServerIdentity(name, "provider:cache-bridge", "accepted"))
                val accepted = AppleLibraryReaderIdentityAuthorization.capture(name, "provider:cache-bridge")
                assertNotNull(accepted.currentToken())
                assertNull(authority.currentToken(), "Explicit acceptance cannot revive old issued work")
                released.complete(Unit)
                assertEquals(ScrobbleSendResult.Failed(DomainError.Protocol.ServerIdentityChanged), pending.await())
                assertEquals(DomainError.Protocol.ServerIdentityChanged, client.validateServerIdentity(), "Old download client remains closed")
            } finally { released.complete(Unit); sender.close() }
        }
    }

    @Test
    fun knownReplacementRejectsLateCachePromotionAndKeepsExistingLocalBytes() = fixture { client ->
        val body = waveAudio()
        fun write(rawId: String): String {
            val id = assertNotNull(client.beginStreamingCache(rawId, AudioContainer.Wav, body.size.toLong(), 1, 0, 1, 1))
            assertTrue(client.appendStreamingCache(id, body.toData(), 0))
            return id
        }
        val retained = write("retained")
        assertTrue(client.finishStreamingCache(retained, body.size.toLong(), 2))
        val late = write("late")
        client.rejectServerIdentity()
        assertFalse(client.appendStreamingCache(late, body.toData(), 0))
        assertFalse(client.finishStreamingCache(late, body.size.toLong(), 3))
        assertNull(client.localPlaybackPlan("late").plan)
        val existing = assertNotNull(client.localPlaybackPlan("retained").plan)
        assertContentEquals(body, FileSystem.SYSTEM.read(existing.filePath.toPath()) { readByteArray() })
    }

    @Test
    fun aSuspendedSuccessfulIdentityProbeCannotUndoAReplacementRejection() = fixture { client ->
        runBlocking {
            val answer = CompletableDeferred<Unit>()
            var probes = 0
            client.identityValidator = { probes++; answer.await(); null }
            val old = async(start = CoroutineStart.UNDISPATCHED) { client.validateServerIdentity() }
            client.rejectServerIdentity()
            answer.complete(Unit)
            assertEquals(DomainError.Protocol.ServerIdentityChanged, old.await())
            assertEquals(DomainError.Protocol.ServerIdentityChanged, client.validateServerIdentity())
            assertEquals(1, probes, "known rejection never implicitly reopens after a later matching answer")
        }
    }

    @Test
    fun savedMetadataOnlySeedsEmptyIdentityAndCannotOverwriteLearnedInstance() {
        val name = "dulcet-apple-identity-seed-${NSUUID().UUIDString}.db"
        val locator = DulcetDriverFactory(name).openDulcetDatabase()
        val path = locator.driver.executeQuery(null, "PRAGMA database_list", { cursor ->
            check(cursor.next().value); QueryResult.Value(requireNotNull(cursor.getString(2)))
        }, 0).value
        locator.close()
        try {
            val learned = ServerIdentityPolicy.identity("dulcet", "learned-instance")
            val metadata = ServerIdentityPolicy.identity("dulcet")
            assertTrue(AppleMediaBindingClient.seedServerIdentity(name, "server", learned))
            assertTrue(AppleMediaBindingClient.seedServerIdentity(name, "server", metadata))
            assertEquals(learned, AppleMediaBindingClient.acceptedServerIdentity(name, "server"))
        } finally {
            listOf("", "-wal", "-shm").forEach { NSFileManager.defaultManager.removeItemAtPath(path + it, null) }
        }
    }

    @Test
    fun streamedAudioPromotesThroughFacadeAndPlaysFromItsExactBytesWithoutNetworkAccess() = fixture { client ->
        val body = waveAudio()
        val write = assertNotNull(client.beginStreamingCache(
            rawId = "cached-wave", container = AudioContainer.Wav, totalLength = body.size.toLong(),
            durationMilliseconds = 1, rangeStart = 32, credentialGeneration = 1, wallClockMilliseconds = 1,
        ))
        assertTrue(client.appendStreamingCache(write, body.copyOfRange(32, body.size).toData(), 32))
        assertFalse(client.isStreamingCacheWriteComplete(write))
        assertTrue(client.appendStreamingCache(write, body.copyOfRange(0, 32).toData(), 0))
        assertTrue(client.isStreamingCacheWriteComplete(write))
        // Regression: the bridge formerly passed a missing content type, rejecting valid bytes.
        assertTrue(client.finishStreamingCache(write, body.size.toLong(), 2))
        client.closeNetworkAccess()
        val outcome = client.localPlaybackPlan("cached-wave")
        assertNull(outcome.errorKind)
        assertNull(outcome.unavailableKind)
        val plan = assertNotNull(outcome.plan)
        assertEquals("Wav", plan.expectedContainer)
        assertEquals(body.size.toLong(), plan.exactByteLength)
        assertContentEquals(body, FileSystem.SYSTEM.read(plan.filePath.toPath()) { readByteArray() })
        val storage = client.offlineLibraryStorage()
        assertNull(storage.errorKind)
        assertEquals(body.size.toLong(), storage.cacheBytes)
        assertEquals(0, storage.downloadBytes)
    }

    @Test
    fun completeNonAudioBodyIsRefusedByFacadeAndNeverBecomesLocallyPlayable() = fixture { client ->
        val body = "<html>an upstream error is not audio</html>".encodeToByteArray()
        val write = assertNotNull(client.beginStreamingCache(
            rawId = "invalid-wave", container = AudioContainer.Wav, totalLength = body.size.toLong(),
            durationMilliseconds = 1, rangeStart = 0, credentialGeneration = 1, wallClockMilliseconds = 1,
        ))
        assertTrue(client.appendStreamingCache(write, body.toData(), 0))
        assertTrue(client.isStreamingCacheWriteComplete(write))
        assertFalse(client.finishStreamingCache(write, body.size.toLong(), 2))
        client.closeNetworkAccess()
        val outcome = client.localPlaybackPlan("invalid-wave")
        assertNull(outcome.plan)
        assertNull(outcome.errorKind)
        assertEquals("notDownloaded", outcome.unavailableKind)
        assertEquals(0, client.offlineLibraryStorage().cacheBytes)
        assertFalse(client.isStreamingCacheWriteComplete(write))
    }

    private fun fixture(block: (AppleDownloadClient) -> Unit) = fixtureWithName { client, _ -> block(client) }

    private fun fixtureWithName(base: String = "https://music.invalid", block: (AppleDownloadClient, String) -> Unit) {
        val name = "dulcet-apple-cache-bridge-${NSUUID().UUIDString}.db"
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "dulcet-apple-cache-bridge-${NSUUID().UUIDString}"
        val locator = DulcetDriverFactory(name).openDulcetDatabase()
        val databasePath = locator.driver.executeQuery(null, "PRAGMA database_list", { cursor ->
            check(cursor.next().value)
            QueryResult.Value(requireNotNull(cursor.getString(2)))
        }, 0).value
        locator.close()
        val client = AppleDownloadClient(
            PlaybackEndpointAccount("provider:cache-bridge", base, "fixture", "fixture", base.startsWith("http://")),
            name, root.toString(),
        )
        try {
            assertNull(client.reconcile(emptyList(), credentialGeneration = 1).errorKind)
            block(client, name)
        } finally {
            client.close()
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
            listOf("", "-wal", "-shm").forEach { NSFileManager.defaultManager.removeItemAtPath(databasePath + it, null) }
        }
    }

    private fun ByteArray.toData() = usePinned { pinned ->
        NSMutableData().also { data ->
            data.setLength(size.toULong())
            memcpy(data.mutableBytes, pinned.addressOf(0), size.toULong())
        }
    }

    /** A complete PCM WAV: eight mono 16-bit samples at 8 kHz. */
    private fun waveAudio(): ByteArray = Buffer().apply {
        writeUtf8("RIFF"); writeIntLe(52); writeUtf8("WAVEfmt "); writeIntLe(16)
        writeShortLe(1); writeShortLe(1); writeIntLe(8_000); writeIntLe(16_000)
        writeShortLe(2); writeShortLe(16); writeUtf8("data"); writeIntLe(16)
        write(ByteArray(16))
    }.readByteArray()
}
