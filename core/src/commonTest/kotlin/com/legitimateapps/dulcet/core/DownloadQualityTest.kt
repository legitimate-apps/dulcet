package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.runTest
import okio.FileSystem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Spec §12.5, §14.5: download quality is separate from streaming quality, stored per device,
 * keeps one copy per song under [DownloadIdentity.ORIGINAL_PROFILE], and records what the file
 * really is beside it.
 */
class DownloadQualityTest {
    @Test
    fun downloadQualityOffersOriginalAndCapsWithoutAutomatic() {
        assertEquals(
            listOf(
                DownloadQuality.Original,
                DownloadQuality.Kbps320,
                DownloadQuality.Kbps256,
                DownloadQuality.Kbps192,
                DownloadQuality.Kbps128,
                DownloadQuality.Kbps96,
            ),
            DownloadQuality.entries,
        )
        assertEquals(DownloadQuality.Original, DownloadQuality.Default)
        assertEquals(listOf("original", "320", "256", "192", "128", "96"), DownloadQuality.entries.map { it.wireName })
        assertEquals(listOf(null, 320, 256, 192, 128, 96), DownloadQuality.entries.map { it.maxBitRateKbps })

        for (quality in DownloadQuality.entries) {
            assertEquals(quality, DownloadQuality.fromWireName(quality.wireName))
            assertEquals(quality, DownloadQuality.decode(quality.wireName))
        }
        assertNull(DownloadQuality.fromWireName("automatic"))
        assertEquals(DownloadQuality.Original, DownloadQuality.decode("automatic"))
        assertEquals(DownloadQuality.Original, DownloadQuality.decode(null))
        assertEquals(DownloadQuality.Original, DownloadQuality.decode("unknown"))
    }

    @Test
    fun cappedDownloadAsksForMp3AtCapAndSongAtOrUnderCapGetsOriginal() = runTest {
        val highBitrate = RecordingTransport(gets = mapOf("getSong" to songResponse(bitRateKbps = 960)))
        val cappedPlan = assertIs<PlaybackResolutionResult.Resolved>(
            PlaybackWireClient(ACCOUNT, highBitrate).resolve(
                downloadRequest(AudioContainer.Flac).withDownloadQuality(DownloadQuality.Kbps256),
            ),
        ).plan.asDownload()

        assertTrue(cappedPlan.isTranscoded())
        assertEquals("stream", cappedPlan.endpoint)
        assertEquals(
            linkedMapOf("id" to TRACK_ID, "format" to "mp3", "maxBitRate" to "256"),
            cappedPlan.parameters,
        )
        assertNull(cappedPlan.parameters["estimateContentLength"])
        assertEquals(AudioContainer.Mp3, cappedPlan.expectedContainer)

        // Song at the cap (256 kbps) gets the original file.
        val atCap = RecordingTransport(gets = mapOf("getSong" to songResponse(bitRateKbps = 256)))
        val atCapPlan = assertIs<PlaybackResolutionResult.Resolved>(
            PlaybackWireClient(ACCOUNT, atCap).resolve(
                downloadRequest(AudioContainer.Flac).withDownloadQuality(DownloadQuality.Kbps256),
            ),
        ).plan.asDownload()

        assertFalse(atCapPlan.isTranscoded())
        assertEquals("stream", atCapPlan.endpoint)
        assertEquals(linkedMapOf("id" to TRACK_ID, "format" to "raw"), atCapPlan.parameters)
        assertEquals(AudioContainer.Flac, atCapPlan.expectedContainer)

        // Song below the cap (128 kbps MP3) gets the original file.
        val underCap = RecordingTransport(gets = mapOf("getSong" to songResponse(bitRateKbps = 128)))
        val underCapPlan = assertIs<PlaybackResolutionResult.Resolved>(
            PlaybackWireClient(ACCOUNT, underCap).resolve(
                downloadRequest(AudioContainer.Mp3).withDownloadQuality(DownloadQuality.Kbps256),
            ),
        ).plan.asDownload()

        assertFalse(underCapPlan.isTranscoded())
        assertEquals(linkedMapOf("id" to TRACK_ID, "format" to "raw"), underCapPlan.parameters)
        assertEquals(AudioContainer.Mp3, underCapPlan.expectedContainer)

        // Original quality skips getSong and always asks for format=raw.
        val originalTransport = RecordingTransport()
        val originalPlan = assertIs<PlaybackResolutionResult.Resolved>(
            PlaybackWireClient(ACCOUNT, originalTransport).resolve(
                downloadRequest(AudioContainer.Flac).withDownloadQuality(DownloadQuality.Original),
            ),
        ).plan.asDownload()

        assertTrue(originalTransport.getEndpoints.isEmpty())
        assertFalse(originalPlan.isTranscoded())
        assertEquals(linkedMapOf("id" to TRACK_ID, "format" to "raw"), originalPlan.parameters)
    }

    /** A song in a format no player knows, such as WavPack, is never asked for as it lies: it would be silent. */
    @Test
    fun aSongInAFormatNoPlayerKnowsComesAsFlacWhereItsLengthIsPromisedAndAsMp3Elsewhere() = runTest {
        assertEquals(AudioContainer.Other, audioContainerOf(suffix = "wv", contentType = "audio/x-wavpack"))
        assertNull(audioContainerOf(suffix = null, contentType = " "), "a server that names no format says nothing")

        suspend fun ask(quality: StreamingQuality, extensions: String): RemotePlaybackWirePlan {
            val transport = RecordingTransport(gets = mapOf("getSong" to songResponse(bitRateKbps = 5_536),
                "getOpenSubsonicExtensions" to response(""""openSubsonicExtensions":[$extensions]""")))
            return assertIs<PlaybackResolutionResult.Resolved>(PlaybackWireClient(ACCOUNT, transport).resolve(
                downloadRequest(AudioContainer.Other).withStreamingQuality(quality))).plan
        }
        val ranges = """{"name":"dulcetMp3Ranges","versions":[1]}"""

        val lossless = ask(StreamingQuality.Original, ranges)
        assertEquals(linkedMapOf("id" to TRACK_ID, "format" to "flac"), lossless.parameters)
        assertEquals(AudioContainer.Flac, lossless.expectedContainer)
        assertTrue(lossless.isTranscoded() && lossless.isKeptWhole())
        assertFalse(AudioContainer.Other in lossless.acceptedContainers(), "the song's own file is refused")

        val elsewhere = ask(StreamingQuality.Original, "")
        assertEquals(linkedMapOf("id" to TRACK_ID, "format" to "mp3", "maxBitRate" to "320"), elsewhere.parameters)
        assertFalse(elsewhere.isKeptWhole())

        val lighter = ask(StreamingQuality.Kbps192, ranges)
        assertEquals(linkedMapOf("id" to TRACK_ID, "format" to "mp3", "maxBitRate" to "192"), lighter.parameters)
        assertEquals(AudioContainer.Mp3, lighter.expectedContainer)
    }

    @Test
    fun downloadedAt256CountsAndPlaysAsDownloadedOfflineAndOnlineWithDeliveredFormat() = withFixture { fixture ->
        val engine = fixture.engine
        val offline = OfflineLibraryPolicy(fixture.database.database, engine)
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        seedCatalogTrack(fixture, TRACK_ID, "flac")

        val identity = DownloadIdentity(SERVER_ID, TRACK_ID, DownloadIdentity.ORIGINAL_PROFILE)
        val row = engine.enqueue(
            DownloadRequest(
                identity = identity,
                expectedContainer = AudioContainer.Flac,
                declaredContentLength = null,
                serverSnapshot = DownloadServerSnapshot(durationMilliseconds = 180_000, sizeBytes = 40_000_000),
                credentialGeneration = 1L,
                wallClockMilliseconds = NOW,
            ),
        )
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(row.downloadId, DownloadQuality.Kbps256)
        engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)

        // No declared Content-Length (cold transcode): accepted after container signature validation.
        val promoted = assertIs<DownloadPromotionResult.Promoted>(
            engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", contentLength = null)),
        ).record

        assertEquals(DownloadIdentity.ORIGINAL_PROFILE, promoted.identity.transcodeProfile)
        assertEquals(DownloadState.Complete, promoted.state)
        assertEquals(AudioContainer.Mp3, promoted.expectedContainer)
        assertEquals("mp3", promoted.deliveredCodec)
        assertEquals(256, promoted.deliveredBitRateKbps)
        assertNull(promoted.transferQuality)
        assertEquals(MP3_BYTES.size.toLong(), promoted.exactByteLength)
        assertEquals(MP3_BYTES.size.toLong(), promoted.fileSizeBytes)

        // Counts as downloaded in OnDeviceMedia, storage stats, and Automatic Downloads (no second copy).
        val sets = OnDeviceMedia.trackSets(fixture.database.database, SERVER_ID, FileSystem.SYSTEM, fixture.root)
        assertEquals(setOf(TRACK_ID), sets.downloaded)
        assertEquals(setOf(TRACK_ID), sets.local)
        assertEquals(MP3_BYTES.size.toLong(), offline.stats(SERVER_ID).downloadBytes)
        val reconciled = offline.reconcileAutomaticDownloads(
            SERVER_ID,
            listOf(
                AutomaticDownloadMember(
                    DownloadRequest(
                        identity = identity,
                        expectedContainer = AudioContainer.Flac,
                        declaredContentLength = null,
                        serverSnapshot = DownloadServerSnapshot(180_000, 40_000_000),
                        credentialGeneration = 1L,
                        wallClockMilliseconds = NOW + 1_000,
                    ),
                    addedAtWallClock = NOW + 1_000,
                ),
            ),
        )
        assertTrue(reconciled.queued.isEmpty(), "existing 256 kbps download must not queue a second copy")
        assertEquals(1, engine.recordsForItem(SERVER_ID, TRACK_ID).size)

        // Plays on every network: online requesting Original (no lower-quality cache fallback) AND offline.
        val onlinePlan = assertIs<OfflinePlaybackPlanResult.Available>(
            offline.offlinePlaybackPlan(
                SERVER_ID,
                TRACK_ID,
                NOW + 2_000,
                requestedQuality = StreamingQuality.Original,
                allowLowerQualityFallback = false,
            ),
        ).plan
        assertEquals(AudioContainer.Mp3, onlinePlan.container)
        assertEquals("mp3", onlinePlan.deliveredCodec)
        assertEquals(256, onlinePlan.deliveredBitRateKbps)
        assertEquals(OfflinePlaybackVerification.Valid, engine.verifyOffline(onlinePlan))

        val offlinePlan = assertIs<OfflinePlaybackPlanResult.Available>(
            offline.offlinePlaybackPlan(
                SERVER_ID,
                TRACK_ID,
                NOW + 3_000,
                requestedQuality = StreamingQuality.Kbps128,
                allowLowerQualityFallback = true,
            ),
        ).plan
        assertEquals(onlinePlan.downloadId, offlinePlan.downloadId)
        assertEquals("mp3", offlinePlan.deliveredCodec)
        assertEquals(256, offlinePlan.deliveredBitRateKbps)

        // Atmos sidecar attaches to the ORIGINAL_PROFILE row and is removed cleanly with it.
        val mixBytes = byteArrayOf(0, 0, 0, 16) + "ftypM4A ".encodeToByteArray()
        FileSystem.SYSTEM.write(fixture.files.mixPath(promoted)) { write(mixBytes) }
        assertEquals(mixBytes.size.toLong(), fixture.files.mixBytes(promoted))
        val marks = fixture.database.database.downloadsQueries.downloadMixMarks(SERVER_ID).executeAsList()
        assertEquals(listOf(TRACK_ID), marks.map { it.raw_id })

        // Removal leaves no row and no file behind.
        assertNotNull(engine.remove(identity))
        assertTrue(engine.recordsForItem(SERVER_ID, TRACK_ID).isEmpty())
        assertFalse(fixture.files.destinationExists(promoted))
        assertFalse(fixture.files.exists(fixture.files.mixPath(promoted)))
        assertNull(engine.retention(identity))
    }

    @Test
    fun aLostCappedDownloadFetchedAgainAsOriginalAcceptsTheOriginal() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        seedCatalogTrack(fixture, TRACK_ID, "flac")
        val identity = DownloadIdentity(SERVER_ID, TRACK_ID, DownloadIdentity.ORIGINAL_PROFILE)
        val row = engine.enqueue(
            DownloadRequest(
                identity = identity,
                expectedContainer = AudioContainer.Flac,
                declaredContentLength = null,
                serverSnapshot = DownloadServerSnapshot(durationMilliseconds = 180_000, sizeBytes = 40_000_000),
                credentialGeneration = 1L,
                wallClockMilliseconds = NOW,
            ),
        )
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(row.downloadId, DownloadQuality.Kbps256, AudioContainer.Flac)
        engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
        val capped = assertIs<DownloadPromotionResult.Promoted>(
            engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", contentLength = null)),
        ).record
        assertEquals(AudioContainer.Mp3, capped.expectedContainer)
        // While the song is on the device, asking about a transfer never renames the file it holds.
        assertEquals(
            AudioContainer.Mp3,
            engine.recordTransferQuality(row.downloadId, DownloadQuality.Original, AudioContainer.Flac)?.expectedContainer,
        )

        engine.repairMissingOrInvalidRow(requireNotNull(engine.record(identity)), NOW + 1_000)
        assertEquals(DownloadState.Queued, engine.prepareManualRetryIfNeeded(identity, NOW + 2_000)?.state)
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(row.downloadId, DownloadQuality.Original, AudioContainer.Flac)
        engine.writeCompletedTemporaryFile(row.downloadId, FLAC_BYTES)
        val original = assertIs<DownloadPromotionResult.Promoted>(
            engine.promote(row.downloadId, DownloadResponseMetadata("audio/flac", contentLength = null)),
        ).record
        assertEquals(AudioContainer.Flac, original.expectedContainer)
        assertNull(original.deliveredBitRateKbps)
    }

    @Test
    fun changedSettingLeavesFinishedDownloadsAloneAndAppliesToQueuedOnes() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))

        val first = engine.enqueue(downloadRowRequest("track:first", AudioContainer.Flac))
        val second = engine.enqueue(downloadRowRequest("track:second", AudioContainer.Flac))

        // First song starts and finishes under 256 kbps.
        val startFirst = assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        assertEquals(first.downloadId, startFirst.record.downloadId)
        engine.recordTransferQuality(first.downloadId, DownloadQuality.Kbps256)
        engine.writeCompletedTemporaryFile(first.downloadId, MP3_BYTES)
        val firstDone = assertIs<DownloadPromotionResult.Promoted>(
            engine.promote(first.downloadId, DownloadResponseMetadata("audio/mpeg", null)),
        ).record

        // Setting changes to 128 kbps: finished download stays MP3 256; queued song downloads at 128.
        val startSecond = assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        assertEquals(second.downloadId, startSecond.record.downloadId)
        engine.recordTransferQuality(second.downloadId, DownloadQuality.Kbps128)
        engine.writeCompletedTemporaryFile(second.downloadId, MP3_BYTES)
        val secondDone = assertIs<DownloadPromotionResult.Promoted>(
            engine.promote(second.downloadId, DownloadResponseMetadata("audio/mpeg", null)),
        ).record

        assertEquals(256, engine.record(first.downloadId)?.deliveredBitRateKbps)
        assertEquals("mp3", engine.record(first.downloadId)?.deliveredCodec)
        assertEquals(DownloadState.Complete, engine.record(first.downloadId)?.state)
        assertEquals(128, secondDone.deliveredBitRateKbps)
        assertEquals("mp3", secondDone.deliveredCodec)
        assertEquals(firstDone.downloadId, engine.record(first.identity)?.downloadId)
    }

    @Test
    fun estimatedAndNoLengthAcceptedWhileTruncatedEnvelopeAndWrongContainerRefused() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))

        // 1. Estimated length mismatch is accepted and records observed file length.
        val estimatedRow = engine.enqueue(downloadRowRequest("track:estimated", AudioContainer.Flac))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(estimatedRow.downloadId, DownloadQuality.Kbps256)
        engine.writeCompletedTemporaryFile(estimatedRow.downloadId, MP3_BYTES)
        val estimatedPromoted = assertIs<DownloadPromotionResult.Promoted>(
            engine.promote(
                estimatedRow.downloadId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Estimated(MP3_BYTES.size + 500L)),
            ),
        ).record
        assertEquals(MP3_BYTES.size.toLong(), estimatedPromoted.exactByteLength)
        assertEquals(256, estimatedPromoted.deliveredBitRateKbps)

        // 2. Truncated body when exact length was given is refused.
        val truncatedRow = engine.enqueue(downloadRowRequest("track:truncated", AudioContainer.Flac))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(truncatedRow.downloadId, DownloadQuality.Kbps256)
        engine.writeCompletedTemporaryFile(truncatedRow.downloadId, MP3_BYTES)
        val truncated = assertIs<DownloadPromotionResult.Rejected>(
            engine.promote(
                truncatedRow.downloadId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size + 100L)),
            ),
        )
        assertEquals(DomainError.Protocol.UnexpectedBinary, truncated.error)
        assertFalse(engine.destinationExists(truncatedRow.downloadId))
        assertFalse(engine.temporaryExists(truncatedRow.downloadId))

        // 3. JSON error envelope at HTTP 200 is refused.
        val jsonEnvelopeRow = engine.enqueue(downloadRowRequest("track:json-env", AudioContainer.Flac))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(jsonEnvelopeRow.downloadId, DownloadQuality.Kbps256)
        val jsonError = """{"subsonic-response":{"status":"failed","error":{"code":0,"message":"cannot transcode"}}}"""
        engine.writeCompletedTemporaryFile(jsonEnvelopeRow.downloadId, jsonError.encodeToByteArray())
        val jsonRejected = assertIs<DownloadPromotionResult.Rejected>(
            engine.promote(jsonEnvelopeRow.downloadId, DownloadResponseMetadata("audio/mpeg", null)),
        )
        assertEquals(DomainError.Server.Known(0), jsonRejected.error)

        // 4. XML error envelope at HTTP 200 is refused.
        val xmlEnvelopeRow = engine.enqueue(downloadRowRequest("track:xml-env", AudioContainer.Flac))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(xmlEnvelopeRow.downloadId, DownloadQuality.Kbps256)
        val xmlError = """<?xml version="1.0" encoding="UTF-8"?><subsonic-response status="failed"><error code="50" message="denied"/></subsonic-response>"""
        engine.writeCompletedTemporaryFile(xmlEnvelopeRow.downloadId, xmlError.encodeToByteArray())
        val xmlRejected = assertIs<DownloadPromotionResult.Rejected>(
            engine.promote(xmlEnvelopeRow.downloadId, DownloadResponseMetadata("audio/mpeg", null)),
        )
        assertEquals(DomainError.Auth.Forbidden, xmlRejected.error)

        // 5. Wrong container (FLAC or WAV returned when MP3 transcode was requested) is refused.
        val wrongContainerRow = engine.enqueue(downloadRowRequest("track:wrong-container", AudioContainer.Flac))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(wrongContainerRow.downloadId, DownloadQuality.Kbps256)
        engine.writeCompletedTemporaryFile(wrongContainerRow.downloadId, FLAC_BYTES)
        assertIs<DownloadPromotionResult.Rejected>(
            engine.promote(wrongContainerRow.downloadId, DownloadResponseMetadata("audio/flac", null)),
        )
        assertFalse(engine.destinationExists(wrongContainerRow.downloadId))
    }

    @Test
    fun busyRetryAfterAndQualityChangeOnInterruptedTransferFollowDownloadRules() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))

        val row = engine.enqueue(downloadRowRequest("track:busy", AudioContainer.Flac))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.recordTransferQuality(row.downloadId, DownloadQuality.Kbps256)
        engine.recordResumeData(row.downloadId, byteArrayOf(1, 2, 3), NOW)

        // 429 with Retry-After honors the server's wait.
        val retry = assertNotNull(engine.recordFailure(row.downloadId, DomainError.Server.Busy(45.seconds), NOW))
        assertFalse(retry.exhausted)
        assertEquals(NOW + 45_000L, retry.retryAtWallClock)

        // Changing quality on an interrupted transfer clears stale resume data from the old quality.
        engine.recordTransferQuality(row.downloadId, DownloadQuality.Kbps128)
        assertEquals(DownloadResumeDecision.RestartFromZero, engine.resumeDecision(row.downloadId, NOW + 45_000L))
        assertContentEquals(ByteArray(0), engine.record(row.downloadId)?.platformResumeData ?: ByteArray(0))
    }

    private fun downloadRequest(container: AudioContainer) = PlaybackResolveRequest(
        playbackSessionId = PlaybackSessionId("session:dlq"),
        attemptId = AttemptId("attempt:dlq"),
        itemId = ProviderItemId(SERVER_ID, TRACK_ID),
        sourceContainer = container,
        supportsTranscodingExtension = false,
        deviceProfile = DEVICE_PROFILE,
        legacyPreference = LegacyPlaybackPreference(null, null),
    )

    private fun downloadRowRequest(rawId: String, container: AudioContainer) = DownloadRequest(
        identity = DownloadIdentity(SERVER_ID, rawId, DownloadIdentity.ORIGINAL_PROFILE),
        expectedContainer = container,
        declaredContentLength = null,
        serverSnapshot = DownloadServerSnapshot(durationMilliseconds = 180_000, sizeBytes = 40_000_000),
        credentialGeneration = 1L,
        wallClockMilliseconds = NOW,
    )

    private fun scheduleContext(wallClock: Long = NOW) = DownloadSchedulingContext(
        serverId = SERVER_ID,
        wallClockMilliseconds = wallClock,
        diskBudgetBytes = 1024L * 1024 * 1024,
        unknownLengthReservationBytes = 1024L * 1024,
        activeTranscodes = ActiveTranscodeCounts(),
    )

    private fun seedCatalogTrack(fixture: Fixture, rawId: String, container: String) {
        fixture.database.database.seenCacheQueries.insertTrack(
            server_id = SERVER_ID,
            raw_id = rawId,
            album_raw_id = null,
            album_ordinal = 0,
            title = "Song",
            normalized_title = "song",
            album_title = null,
            normalized_album_title = "",
            artist_name = "Artist",
            artist_raw_id = null,
            disc_number = null,
            track_number = 1,
            duration_milliseconds = 180_000,
            source_container = container,
            artwork_key = null,
            starred = 0,
            starred_at = null,
            user_rating = null,
            play_count = null,
            played = null,
            fetched_at_wall = NOW,
            fetched_epoch = null,
            issue_seq = 1,
            last_access_wall = NOW,
            atmos = 1,
            track_gain_db = null,
            track_peak = null,
            genre = null, added = null,
        )
    }

    private fun songResponse(bitRateKbps: Int) = response(""""song":{"id":"$TRACK_ID","bitRate":$bitRateKbps}""")

    private fun response(payload: String): AuthenticatedEndpointResponse {
        val body = """{"subsonic-response":{"status":"ok",$payload}}""".encodeToByteArray()
        return AuthenticatedEndpointResponse(
            statusCode = 200,
            body = body,
            redactedUrl = "https://music.invalid:443/rest/getSong.view?<redacted>",
            headers = AuthenticatedEndpointResponseHeaders(
                contentType = "application/json",
                contentLength = PlaybackContentLength.Exact(body.size.toLong()),
                retryAfter = null,
                acceptRanges = null,
                contentRange = null,
            ),
            requestTrace = RequestTrace.observed(
                endpoint = "getSong",
                method = "GET",
                redactedUrl = "https://music.invalid:443/rest/getSong.view?<redacted>",
                authenticationLocation = AuthenticationLocation.Query,
                queryAuthenticationParameters = emptySet(),
                formAuthenticationParameters = emptySet(),
                channels = emptySet(),
                requestedProtocolVersion = "1.16.1",
                saltFingerprint = "fixture",
            ),
        )
    }

    private class RecordingTransport(
        private val gets: Map<String, AuthenticatedEndpointResponse> = emptyMap(),
    ) : PlaybackEndpointTransport {
        val getEndpoints = mutableListOf<String>()

        override suspend fun get(
            endpoint: String,
            parameters: Map<String, String>,
            options: AuthenticatedEndpointRequestOptions,
        ): AuthenticatedEndpointResponse {
            getEndpoints += endpoint
            return gets[endpoint] ?: error("unexpected GET $endpoint")
        }

        override suspend fun postJson(
            endpoint: String,
            parameters: Map<String, String>,
            jsonBody: String,
        ): AuthenticatedEndpointResponse = error("unexpected POST $endpoint")

        override fun close() = Unit
    }

    private class Fixture(
        val database: DulcetDatabaseStore,
        val root: okio.Path,
        val files: DownloadFileStore,
        val engine: DownloadPolicyEngine,
    )

    private inline fun withFixture(block: (Fixture) -> Unit) {
        val database = DulcetDatabaseStore.open(createTestDriver())
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "dulcet-dlq-${secureRandomBytes(8).toLowerHex()}"
        val files = DownloadFileStore(root.toString(), FileSystem.SYSTEM)
        val engine = DownloadPolicyEngine(database.database, files)
        try {
            block(Fixture(database, root, files, engine))
        } finally {
            database.close()
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    private companion object {
        const val SERVER_ID = "server:dlq"
        const val TRACK_ID = "track:dlq-opaque"
        const val NOW = 1_795_000_000_000L
        val MP3_BYTES = "ID3".encodeToByteArray() + ByteArray(61) { 0x11 }
        val FLAC_BYTES = "fLaC".encodeToByteArray() + ByteArray(60) { 0x22 }
        val ACCOUNT = PlaybackEndpointAccount(
            providerInstanceId = SERVER_ID,
            normalizedBaseUrl = "https://music.invalid",
            username = "dlq-user",
            password = "dlq-password",
            allowLocalHttp = false,
        )
        val DEVICE_PROFILE = PlaybackDeviceProfile(
            name = "Dulcet download",
            platform = "Test",
            maxAudioBitrate = 1_000_000,
            maxTranscodingAudioBitrate = 320_000,
            directPlayProfiles = listOf(
                DirectPlayAudioProfile(
                    containers = AudioContainer.entries,
                    audioCodecs = listOf("mp3", "aac", "flac", "vorbis", "pcm", "eac3"),
                    maxAudioChannels = 8,
                ),
            ),
            transcodingProfiles = listOf(
                TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2),
            ),
        )
    }
}
