package com.legitimateapps.dulcet.core

import okio.Buffer
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.ForwardingSource
import okio.Path
import okio.Source
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DownloadPolicyTest {
    @Test
    fun missingMixEnvelopeLeavesCompleteStereoAndRemovalOwnsBothFiles() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = engine.enqueue(request())
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId,
            DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))))
        val files = fixture.files
        val error = """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"not found"}}}"""
        files.writeTemporary(row, error.encodeToByteArray())
        val result = validateDownloadFile(files, files.temporaryPath(row), AudioContainer.Mp4, "audio/mp4", null)
        assertEquals(70, assertIs<PlaybackStreamValidationResult.Failure>(result.result).envelopeCode)
        assertEquals(DownloadState.Complete, engine.record(row.downloadId)?.state)
        assertContentEquals(MP3_BYTES, files.readOrNull(files.destinationPath(row)))
        val prefix = byteArrayOf(0, 0, 0, 16) + "ftypM4A ".encodeToByteArray()
        FileSystem.SYSTEM.write(files.mixPath(row)) { write(prefix) }
        assertEquals(prefix.size.toLong(), files.mixBytes(row))
        val fullBudget = MP3_BYTES.size.toLong() + prefix.size
        assertFalse(engine.reserveMediaSpace(SERVER_ID, fullBudget, 1L))
        assertTrue(engine.reserveMediaSpace(SERVER_ID, fullBudget + 1, 1L))
        assertIs<PlaybackStreamValidationResult.Audio>(validateDownloadFile(
            files, files.mixPath(row), AudioContainer.Mp4, "application/octet-stream",
            PlaybackContentLength.Exact(files.mixBytes(row))).result)
        engine.remove(row.identity)
        assertFalse(files.destinationExists(row))
        assertFalse(files.exists(files.mixPath(row)))
    }

    @Test
    fun reconciliationIsMandatoryAndCompositeIdentityKeepsProfilesSeparate() = withFixture { fixture ->
        assertFailsWith<IllegalStateException> { fixture.engine.enqueue(request()) }
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))

        val original = fixture.engine.enqueue(request())
        val duplicate = fixture.engine.enqueue(request())
        val transcoded = fixture.engine.enqueue(
            request(identity = DownloadIdentity(SERVER_ID, OPAQUE_RAW_ID, "mp3:320")),
        )

        assertEquals(original.downloadId, duplicate.downloadId)
        assertNotEquals(original.downloadId, transcoded.downloadId)
        assertEquals(OPAQUE_RAW_ID, original.identity.rawId)
        assertEquals(OPAQUE_RAW_ID, transcoded.identity.rawId)
    }

    @Test
    fun relaunchReconciliationInterruptsMissingTasksCancelsOrphansAndDeletesCrashTemps() =
        withFixture { fixture ->
            fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            val row = fixture.engine.enqueue(request())
            assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext()))
            fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)

            val relaunched = DownloadPolicyEngine(fixture.database.database, fixture.files)
            val orphan = DownloadId("download:orphan-task")
            val result = relaunched.reconcile(
                outstandingTasks = listOf(OutstandingDownloadTask(orphan)),
                currentCredentialGenerations = mapOf(SERVER_ID to 1L),
            )

            assertEquals(setOf(orphan), result.taskIdsToCancel)
            assertEquals(setOf(row.downloadId), result.interruptedRows)
            assertEquals(setOf(row.downloadId), result.deletedTemporaryFiles)
            assertEquals(DownloadState.Interrupted, relaunched.record(row.downloadId)?.state)
            assertFalse(FileSystem.SYSTEM.exists(relaunched.temporaryFilePath(row.downloadId).toPath()))
        }

    /**
     * A temporary file no task owns survives relaunch only for a row whose transfer ENDED and was
     * recorded, and only when the platform says it resumes it; the default (Apple's) keeps none. A
     * row still downloading with no task died mid-write: its file is never offered, whatever the
     * platform answers.
     */
    @Test
    fun relaunchKeepsATemporaryFileOnlyForAnEndedTransferThePlatformResumes() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val ended = fixture.engine.enqueue(request())
        assertEquals(ended.downloadId, assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext())).record.downloadId)
        fixture.engine.writeCompletedTemporaryFile(ended.downloadId, MP3_BYTES)
        fixture.engine.recordFailure(ended.downloadId, DomainError.Transport.Unreachable, NOW)
        val crashed = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "raw:crashed", DownloadIdentity.ORIGINAL_PROFILE)))
        assertEquals(crashed.downloadId, assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext())).record.downloadId)
        fixture.engine.writeCompletedTemporaryFile(crashed.downloadId, MP3_BYTES)
        val offered = mutableListOf<DownloadId>()

        val resuming = DownloadPolicyEngine(fixture.database.database, fixture.files)
        val first = resuming.reconcile(emptyList(), mapOf(SERVER_ID to 1L)) { row -> offered += row.downloadId; true }

        assertEquals(listOf(ended.downloadId), offered, "only the ended transfer's row is asked")
        assertEquals(setOf(crashed.downloadId), first.deletedTemporaryFiles)
        assertTrue(FileSystem.SYSTEM.exists(resuming.temporaryFilePath(ended.downloadId).toPath()))
        assertFalse(FileSystem.SYSTEM.exists(resuming.temporaryFilePath(crashed.downloadId).toPath()))
        assertEquals(DownloadState.Interrupted, resuming.record(ended.downloadId)?.state)

        val byDefault = DownloadPolicyEngine(fixture.database.database, fixture.files)
        val second = byDefault.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        assertEquals(setOf(ended.downloadId), second.deletedTemporaryFiles, "the default keeps no temporary file")
        assertFalse(FileSystem.SYSTEM.exists(byDefault.temporaryFilePath(ended.downloadId).toPath()))
    }

    @Test
    fun credentialGenerationChangeCancelsAndRequeuesOutstandingTask() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request())
        assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext()))

        val relaunched = DownloadPolicyEngine(fixture.database.database, fixture.files)
        val result = relaunched.reconcile(
            listOf(OutstandingDownloadTask(row.downloadId)),
            mapOf(SERVER_ID to 2L),
        )

        assertEquals(setOf(row.downloadId), result.taskIdsToCancel)
        assertEquals(DownloadState.Queued, relaunched.record(row.downloadId)?.state)
        assertEquals(2L, relaunched.record(row.downloadId)?.credentialGeneration)
    }

    @Test
    fun relaunchSchedulesPreviouslyCompletedAndStaleDownloadsWhoseFilesAreMissing() {
        for (stale in listOf(false, true)) withFixture { fixture ->
            fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            val row = fixture.engine.enqueue(request())
            fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
            val promoted = assertIs<DownloadPromotionResult.Promoted>(fixture.engine.promote(
                row.downloadId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong())),
            )).record
            if (stale) fixture.engine.reconcileServerItem(
                row.identity,
                DownloadServerSnapshot(durationMilliseconds = 2_000, sizeBytes = MP3_BYTES.size + 1L),
            )
            assertEquals(if (stale) DownloadState.Stale else DownloadState.Complete,
                fixture.engine.record(row.downloadId)?.state)
            FileSystem.SYSTEM.delete(fixture.files.destinationPath(promoted))

            // Apple's saved launch calls reconcile and then schedule, without a new enqueue or
            // Reconnect. A lost file must therefore be fetched again, even for a completed row.
            val relaunched = DownloadPolicyEngine(fixture.database.database, fixture.files)
            val result = relaunched.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            assertEquals(setOf(row.downloadId), result.interruptedRows)
            assertEquals(DownloadState.Interrupted, relaunched.record(row.downloadId)?.state)
            val scheduled = assertIs<DownloadScheduleResult.Start>(relaunched.schedule(scheduleContext()))
            assertEquals(row.downloadId, scheduled.record.downloadId)
            assertEquals(row.identity, scheduled.record.identity)
            assertEquals(1L, scheduled.record.credentialGeneration)
            assertEquals(DownloadScheduleResult.NothingQueued, relaunched.schedule(scheduleContext()))
        }
    }

    @Test
    fun aNewPasswordKeepsTheSongsThatAreHere() {
        for (stale in listOf(false, true)) withFixture { fixture ->
            fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            val row = fixture.engine.enqueue(request())
            fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
            assertIs<DownloadPromotionResult.Promoted>(fixture.engine.promote(
                row.downloadId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong())),
            ))
            if (stale) fixture.engine.reconcileServerItem(
                row.identity,
                DownloadServerSnapshot(durationMilliseconds = 2_000, sizeBytes = MP3_BYTES.size + 1L),
            )

            val changed = DownloadPolicyEngine(fixture.database.database, fixture.files)
            changed.reconcile(emptyList(), mapOf(SERVER_ID to 2L))
            assertEquals(if (stale) DownloadState.Stale else DownloadState.Complete, changed.record(row.downloadId)?.state)
            assertEquals(2L, changed.record(row.downloadId)?.credentialGeneration)
            val next = changed.schedule(scheduleContext())
            if (stale) assertTrue(assertIs<DownloadScheduleResult.Start>(next).record.isRefreshing)
            else assertEquals(DownloadScheduleResult.NothingQueued, next)
        }
    }

    @Test
    fun inconsistentSourceSizesKeepThePlayableCopyWithoutRepeatedDownloads() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val size = MP3_BYTES.size.toLong()
        fun deliver(row: DownloadRecord): DownloadPromotionResult {
            engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
            return engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(size)))
        }
        val inaccurate = engine.enqueue(request().copy(serverSnapshot = DownloadServerSnapshot(null, size + 1)))
        assertIs<DownloadPromotionResult.Promoted>(deliver(inaccurate))
        engine.reconcileServerItem(inaccurate.identity, DownloadServerSnapshot(null, size + 2))
        assertEquals(DownloadScheduleResult.NothingQueued, engine.schedule(scheduleContext()))

        val original = engine.enqueue(request(DownloadIdentity(SERVER_ID, "original", DownloadIdentity.ORIGINAL_PROFILE)))
        assertIs<DownloadPromotionResult.Promoted>(deliver(original))
        val changed = DownloadServerSnapshot(null, size + 3)
        engine.reconcileServerItem(original.identity, changed)
        assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        assertEquals(original.fileRelativePath, assertIs<DownloadPromotionResult.AlreadyPromoted>(deliver(original)).record.fileRelativePath)
        engine.reconcileServerItem(original.identity, changed)
        assertEquals(DownloadScheduleResult.NothingQueued, engine.schedule(scheduleContext()))
    }

    @Test
    fun aRequestedSongKeepsPlayingUntilTheLatestOriginalTakesItsPlace() = withFixture { fixture ->
        val engine = fixture.engine
        val files = fixture.files
        val policy = OfflineLibraryPolicy(fixture.database.database, engine)
        val cache = SeenCacheStore(fixture.database, SeenCacheWallClock { NOW })
            .bind(CacheBinding(SERVER_ID, "http://127.0.0.1", "fixture"))
        fun source(size: Long, container: AudioContainer) = cache.writeEntities(
            CacheWriteStamp(cache.issue(), NOW, null), CacheEntitySource.Detail,
            CacheEntities(tracks = listOf(CacheTrackRecord(OPAQUE_RAW_ID, null, "Song",
                sourceContainer = container, sourceSizeBytes = size))),
        )
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        source(MP3_BYTES.size.toLong(), AudioContainer.Mp3)
        val row = engine.enqueue(request())
        fun deliver(bytes: ByteArray, type: String): DownloadPromotionResult {
            engine.writeCompletedTemporaryFile(row.downloadId, bytes)
            return engine.promote(row.downloadId, DownloadResponseMetadata(type, PlaybackContentLength.Exact(bytes.size.toLong())))
        }
        assertIs<DownloadPromotionResult.Promoted>(deliver(MP3_BYTES, "audio/mpeg"))
        val playing = assertIs<OfflinePlaybackPlanResult.Available>(engine.offlinePlaybackPlan(row.identity)).plan
        policy.setProtectedIdentities(setOf(row.identity))
        FileSystem.SYSTEM.write(files.mixPath(row)) { writeUtf8("mix") }

        source(32, AudioContainer.Wav)
        val context = scheduleContext()
        assertEquals(DownloadScheduleResult.WaitingForUnmeteredNetwork,
            engine.schedule(context.copy(allowAutomaticDownloads = false)))
        assertEquals(DownloadScheduleResult.NotEnoughSpace,
            engine.schedule(context.copy(freeSpace = DownloadFreeSpace(31, 100))))
        assertIs<DownloadScheduleResult.Start>(engine.schedule(context))
        assertEquals(DownloadScheduleResult.NothingQueued, engine.schedule(context))
        source(64, AudioContainer.Wav)
        assertIs<DownloadPromotionResult.Rejected>(deliver(wav(32), "audio/wav"))
        val retry = requireNotNull(engine.recordFailure(row.downloadId, DomainError.Protocol.UnexpectedBinary, NOW))
        assertEquals(DownloadState.Stale, engine.record(row.downloadId)?.state)
        assertEquals(DownloadScheduleResult.NothingQueued, engine.schedule(context))
        val ready = context.copy(wallClockMilliseconds = retry.retryAtWallClock)
        assertIs<DownloadScheduleResult.Start>(engine.schedule(ready))
        val restored = DownloadPolicyEngine(fixture.database.database, fixture.files)
        restored.reconcile(listOf(OutstandingDownloadTask(row.downloadId)), mapOf(SERVER_ID to 1L))
        assertEquals(DownloadScheduleResult.NothingQueued, restored.schedule(ready))
        val current = assertIs<DownloadPromotionResult.Promoted>(deliver(wav(64), "audio/wav")).record
        assertTrue(current.fileRelativePath.endsWith(".wav"))
        assertEquals(64L, current.exactByteLength)
        assertEquals(DownloadState.Complete, current.state)
        assertEquals(DownloadScheduleResult.NothingQueued, engine.schedule(ready))
        assertIs<OfflinePlaybackLoadResult.Audio>(engine.loadOffline(playing))
        assertTrue(files.exists(files.mixPath(row)))
        assertFalse(files.exists(files.mixPath(current)))
        policy.setProtectedIdentities(emptySet())
        assertFalse(files.destinationExists(row))
        assertFalse(files.exists(files.mixPath(row)))
        assertTrue(files.destinationExists(current))
    }

    @Test
    fun exactLengthMustMatchBeforePromotionAndEstimatedLengthNeverRejectsTerminalBodyEnd() =
        withFixture { fixture ->
            fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            val mismatch = fixture.engine.enqueue(
                request(declaredLength = PlaybackContentLength.Exact(MP3_BYTES.size + 1L)),
            )
            fixture.engine.writeCompletedTemporaryFile(mismatch.downloadId, MP3_BYTES)

            assertIs<DownloadPromotionResult.Rejected>(
                fixture.engine.promote(
                    mismatch.downloadId,
                    DownloadResponseMetadata(
                        "audio/mpeg",
                        PlaybackContentLength.Exact(MP3_BYTES.size + 1L),
                    ),
                ),
            )
            assertIs<OfflinePlaybackPlanResult.NotDownloaded>(
                fixture.engine.offlinePlaybackPlan(mismatch.identity),
            )

            val estimated = fixture.engine.enqueue(
                request(
                    identity = DownloadIdentity(SERVER_ID, "opaque:estimated", "mp3:192"),
                    declaredLength = PlaybackContentLength.Estimated(MP3_BYTES.size + 100L),
                ),
            )
            fixture.engine.writeCompletedTemporaryFile(estimated.downloadId, MP3_BYTES)
            val promoted = assertIs<DownloadPromotionResult.Promoted>(
                fixture.engine.promote(
                    estimated.downloadId,
                    DownloadResponseMetadata(
                        "audio/mpeg",
                        PlaybackContentLength.Estimated(MP3_BYTES.size + 100L),
                    ),
                ),
            )
            assertEquals(MP3_BYTES.size.toLong(), promoted.record.exactByteLength)
            assertEquals(MP3_BYTES.size.toLong(), promoted.record.fileSizeBytes)
            assertFalse(FileSystem.SYSTEM.exists(fixture.engine.temporaryFilePath(estimated.downloadId).toPath()))
        }

    @Test
    fun duplicateDeliveryIsHarmlessAndOfflinePlanReadsOnlyPromotedBytes() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request())
        fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(
                row.downloadId,
                DownloadResponseMetadata(
                    "audio/mpeg",
                    PlaybackContentLength.Exact(MP3_BYTES.size.toLong()),
                ),
            ),
        )
        assertIs<DownloadPromotionResult.AlreadyPromoted>(
            fixture.engine.promote(
                row.downloadId,
                DownloadResponseMetadata("audio/mpeg", null),
            ),
        )

        val plan = assertIs<OfflinePlaybackPlanResult.Available>(
            fixture.engine.offlinePlaybackPlan(row.identity),
        ).plan
        val loaded = assertIs<OfflinePlaybackLoadResult.Audio>(fixture.engine.loadOffline(plan))
        assertContentEquals(MP3_BYTES, loaded.bytes)
        assertEquals(row.downloadId, plan.downloadId)
    }

    @Test
    fun schedulerPreservesEnqueueOrderAndEnforcesDiskAndPlaybackReservations() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val first = fixture.engine.enqueue(request())
        fixture.engine.enqueue(
            request(identity = DownloadIdentity(SERVER_ID, "opaque:second", "mp3:320")),
        )

        assertIs<DownloadScheduleResult.DiskBudgetExceeded>(
            fixture.engine.schedule(scheduleContext(diskBudgetBytes = MP3_BYTES.size - 1L)),
        )
        val start = assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext()))
        assertEquals(first.downloadId, start.record.downloadId)
        assertEquals(first.downloadId.value, start.platformTaskIdentifier)

        assertIs<DownloadScheduleResult.TranscodeBudgetReservedForPlayback>(
            fixture.engine.schedule(
                scheduleContext(
                    playbackSessionActive = true,
                    activeTranscodes = ActiveTranscodeCounts(downloads = 1),
                ),
            ),
        )
    }

    @Test
    fun interruptedAndCompletedDownloadsSurviveARelaunchAfterAMonth() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val partial = fixture.engine.enqueue(request())
        val busy = fixture.engine.recordFailure(
            partial.downloadId,
            DomainError.Server.Busy(30.seconds),
            NOW,
        )
        assertEquals(NOW + 30.seconds.inWholeMilliseconds, busy?.retryAtWallClock)

        fixture.engine.recordResumeData(partial.downloadId, byteArrayOf(1, 2, 3), NOW)
        assertIs<DownloadResumeDecision.Resume>(
            fixture.engine.resumeDecision(partial.downloadId, NOW + 7.days.inWholeMilliseconds),
        )
        assertIs<DownloadResumeDecision.RestartFromZero>(
            fixture.engine.resumeDecision(partial.downloadId, NOW + 7.days.inWholeMilliseconds + 1),
        )

        val complete = fixture.engine.enqueue(
            request(identity = DownloadIdentity(SERVER_ID, "opaque:complete", DownloadIdentity.ORIGINAL_PROFILE)),
        )
        fixture.engine.writeCompletedTemporaryFile(complete.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(
                complete.downloadId,
                DownloadResponseMetadata(
                    "audio/mpeg",
                    PlaybackContentLength.Exact(MP3_BYTES.size.toLong()),
                ),
            ),
        )
        val rounded = fixture.engine.reconcileServerItem(
            complete.identity,
            DownloadServerSnapshot(durationMilliseconds = 2_000, sizeBytes = MP3_BYTES.size.toLong()),
        )
        assertEquals(DownloadState.Complete, rounded?.state)
        fixture.database.database.downloadsQueries.markDownloadStale(complete.downloadId.value)
        assertIs<OfflinePlaybackPlanResult.Available>(fixture.engine.offlinePlaybackPlan(complete.identity))

        val relaunched = DownloadPolicyEngine(fixture.database.database, fixture.files)
        relaunched.reconcile(emptyList(), mapOf(SERVER_ID to 1L), NOW + 31.days.inWholeMilliseconds)
        assertEquals(DownloadState.Interrupted, relaunched.record(partial.downloadId)?.state)
        assertEquals(DownloadState.Complete, relaunched.record(complete.downloadId)?.state)
    }

    @Test
    fun onlyTheSameRouteAndSignInResumeTheKeptRequest() = withFixture { fixture ->
        fun start(generation: Long) = DownloadPolicyEngine(fixture.database.database, fixture.files, keepsResumeDataInFiles = true)
            .also { it.reconcile(emptyList(), mapOf(SERVER_ID to generation), NOW) }
        val first = start(1)
        val id = first.enqueue(request()).downloadId
        val home = "https://home.invalid/music"
        val data = "opaque-sign-in".encodeToByteArray()
        first.recordResumeData(id, data, NOW, 10, home)
        val next = start(1)
        assertFalse(next.record(id)!!.platformResumeData!!.decodeToString().contains("opaque-sign-in"))
        assertContentEquals(data, assertIs<DownloadResumeDecision.Resume>(next.resumeDecision(id, NOW, home)).data)
        assertIs<DownloadResumeDecision.RestartFromZero>(next.resumeDecision(id, NOW, "https://away.invalid/music"))
        assertTrue(fixture.files.resumeDataIds().isEmpty())
        next.pauseForUnmeteredNetwork(id, data, NOW, 20, home)
        assertContentEquals(data, assertIs<DownloadResumeDecision.Resume>(next.resumeDecision(id, NOW, home)).data)
        assertIs<DownloadResumeDecision.RestartFromZero>(start(2).resumeDecision(id, NOW, home))
        assertTrue(fixture.files.resumeDataIds().isEmpty())
    }

    /** The file holds a sign-in, so none may stay that no row asks for. */
    @Test
    fun theNextStartKeepsOnlyResumeFilesThatAreStillOfUse() = withFixture { fixture ->
        fun start() = DownloadPolicyEngine(fixture.database.database, fixture.files, keepsResumeDataInFiles = true)
            .also { it.reconcile(emptyList(), mapOf(SERVER_ID to 1L), NOW) }
        val data = byteArrayOf(1, 2, 3)
        val first = start()
        val (useful, withoutFile, tooOld, inDatabase) = listOf("useful", "without-file", "too-old", "in-database").map {
            first.enqueue(request(DownloadIdentity(SERVER_ID, it, DownloadIdentity.ORIGINAL_PROFILE))).downloadId
        }
        assertEquals(listOf(true, false, true), listOf(10L, 10L, 11L).map { first.recordResumeData(useful, data, NOW, it) })
        first.recordResumeData(withoutFile, data, NOW, 10)
        fixture.files.deleteResumeData(withoutFile)
        first.recordResumeData(tooOld, data, NOW - 7.days.inWholeMilliseconds - 1, 10)
        fixture.database.database.downloadsQueries.updateDownloadResumeData(data, NOW, inDatabase.value)
        fixture.files.writeResumeData(DownloadId("without-row"), data)

        val next = start()

        assertEquals(setOf(useful), fixture.files.resumeDataIds())
        assertEquals(listOf(useful), listOf(useful, withoutFile, tooOld, inDatabase).filter { next.record(it)?.platformResumeData != null })
        assertContentEquals(data, assertIs<DownloadResumeDecision.Resume>(next.resumeDecision(useful, NOW)).data)
    }

    @Test
    fun rejectedResumeDataClearsThePayloadAndIsImmediatelyRestartedFromZero() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request())
        assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext()))
        fixture.engine.recordResumeData(row.downloadId, byteArrayOf(1, 2, 3), NOW)

        fixture.engine.rejectResumeData(row.downloadId)

        assertEquals(DownloadState.Queued, fixture.engine.record(row.downloadId)?.state)
        assertIs<DownloadResumeDecision.RestartFromZero>(
            fixture.engine.resumeDecision(row.downloadId, NOW),
        )
        val restarted = assertIs<DownloadScheduleResult.Start>(
            fixture.engine.schedule(scheduleContext()),
        )
        assertEquals(row.downloadId, restarted.record.downloadId)
    }

    @Test
    fun retryBoundaryIsExposedUntilInterruptedWorkBecomesEligible() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request())
        val retryAt = NOW + 30.seconds.inWholeMilliseconds
        fixture.engine.recordFailure(row.downloadId, DomainError.Server.Busy(30.seconds), NOW)

        assertEquals(retryAt, fixture.engine.nextRetryNotBefore(SERVER_ID))
        assertIs<DownloadScheduleResult.NothingQueued>(
            fixture.engine.schedule(scheduleContext(wallClockMilliseconds = retryAt - 1)),
        )
        val restarted = assertIs<DownloadScheduleResult.Start>(
            fixture.engine.schedule(scheduleContext(wallClockMilliseconds = retryAt)),
        )
        assertEquals(row.downloadId, restarted.record.downloadId)
    }

    @Test
    fun failedUnlinkLeavesOnlyThatFileForNextLaunch() {
        var blocked: Path? = null
        withFixture(object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun delete(path: Path, mustExist: Boolean) {
                if (path == blocked) throw okio.IOException("busy")
                super.delete(path, mustExist)
            }
        }) { fixture ->
            fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            val row = fixture.engine.enqueue(request())
            val partial = fixture.files.temporaryPath(row)
            val destination = fixture.files.destinationPath(row)
            FileSystem.SYSTEM.write(partial) { write(MP3_BYTES) }
            FileSystem.SYSTEM.write(destination) { write(MP3_BYTES) }
            blocked = partial
            fixture.engine.removeAccountData(SERVER_ID)
            assertNull(fixture.engine.record(row.downloadId))
            assertFalse(FileSystem.SYSTEM.exists(destination))
            assertTrue(FileSystem.SYSTEM.exists(partial))
            blocked = null
            fixture.engine.sweepRetiredFiles()
            assertFalse(FileSystem.SYSTEM.exists(partial))
        }
    }

    @Test
    fun accountRemovalDeletesOwnedMediaAndEveryServerScopedDatabaseRow() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L, OTHER_SERVER_ID to 1L))
        val completed = fixture.engine.enqueue(request())
        fixture.engine.writeCompletedTemporaryFile(completed.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(
                completed.downloadId,
                DownloadResponseMetadata(
                    "audio/mpeg",
                    PlaybackContentLength.Exact(MP3_BYTES.size.toLong()),
                ),
            ),
        )
        val partial = fixture.engine.enqueue(
            request(identity = DownloadIdentity(SERVER_ID, "opaque:partial", "mp3:192")),
        )
        fixture.engine.writeCompletedTemporaryFile(partial.downloadId, MP3_BYTES)
        val other = fixture.engine.enqueue(
            request(identity = DownloadIdentity(OTHER_SERVER_ID, "opaque:other", "original")),
        )
        seedEveryNonDownloadServerTable(fixture)

        assertEquals(
            // Two retained media rows now also own two identity-only metadata rows, two pins,
            // and two explicit-retention rows. All six participate in account removal.
            29L,
            fixture.database.database.serverDataQueries.countRowsForServer(SERVER_ID)
                .executeAsOne().sum,
        )
        assertTrue(FileSystem.SYSTEM.exists(fixture.files.destinationPath(completed)))
        assertTrue(FileSystem.SYSTEM.exists(fixture.files.temporaryPath(partial)))

        fixture.engine.removeAccountData(SERVER_ID)

        assertEquals(
            0L,
            fixture.database.database.serverDataQueries.countRowsForServer(SERVER_ID)
                .executeAsOne().sum,
        )
        assertFalse(FileSystem.SYSTEM.exists(fixture.files.destinationPath(completed)))
        assertFalse(FileSystem.SYSTEM.exists(fixture.files.temporaryPath(partial)))
        assertEquals(DownloadState.Queued, fixture.engine.record(other.downloadId)?.state)
        assertTrue(
            fixture.database.database.serverDataQueries.countRowsForServer(OTHER_SERVER_ID)
                .executeAsOne().sum!! > 0,
        )
    }

    @Test
    fun removingOneDownloadDeletesItsFilesAndRowAndLeavesEveryOtherRow() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val completed = fixture.engine.enqueue(request())
        fixture.engine.writeCompletedTemporaryFile(completed.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(
                completed.downloadId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong())),
            ),
        )
        val partial = fixture.engine.enqueue(
            request(identity = DownloadIdentity(SERVER_ID, "opaque:partial", DownloadIdentity.ORIGINAL_PROFILE)),
        )
        fixture.engine.writeCompletedTemporaryFile(partial.downloadId, MP3_BYTES)
        val kept = fixture.engine.enqueue(
            request(identity = DownloadIdentity(SERVER_ID, "opaque:kept", DownloadIdentity.ORIGINAL_PROFILE)),
        )
        assertEquals(
            listOf(completed.downloadId, partial.downloadId, kept.downloadId),
            fixture.engine.records(SERVER_ID).map(DownloadRecord::downloadId),
        )

        assertEquals(completed.downloadId, fixture.engine.remove(completed.identity)?.downloadId)
        assertEquals(partial.downloadId, fixture.engine.remove(partial.identity)?.downloadId)

        assertFalse(FileSystem.SYSTEM.exists(fixture.files.destinationPath(completed)))
        assertFalse(FileSystem.SYSTEM.exists(fixture.files.temporaryPath(partial)))
        assertNull(fixture.engine.record(completed.downloadId))
        assertNull(fixture.engine.record(partial.downloadId))
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(fixture.engine.offlinePlaybackPlan(completed.identity))
        assertEquals(listOf(kept.downloadId), fixture.engine.records(SERVER_ID).map(DownloadRecord::downloadId))
        assertNull(fixture.engine.remove(completed.identity), "a second removal finds nothing to remove")
    }

    @Test
    fun aFileFarLargerThanTheValidationWindowPromotesFromABoundedPrefix() {
        val reading = CountingFileSystem(FileSystem.SYSTEM)
        withFixture(reading) { fixture ->
            fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            val large = wav(DOWNLOAD_VALIDATION_WINDOW_BYTES.toInt() * 16 + 3)
            val row = fixture.engine.enqueue(request(declaredLength = PlaybackContentLength.Exact(large.size.toLong()), container = AudioContainer.Wav))
            fixture.engine.writeCompletedTemporaryFile(row.downloadId, large)
            reading.bytesRead = 0

            val promoted = assertIs<DownloadPromotionResult.Promoted>(
                fixture.engine.promote(
                    row.downloadId,
                    DownloadResponseMetadata("audio/wav", PlaybackContentLength.Exact(large.size.toLong())),
                ),
            )

            assertEquals(large.size.toLong(), promoted.record.fileSizeBytes, "the size is the file's length on disk")
            assertTrue(
                reading.bytesRead in 1..DOWNLOAD_VALIDATION_WINDOW_BYTES,
                "validation read ${reading.bytesRead} of ${large.size} bytes; it may read only its window",
            )
            val plan = assertIs<OfflinePlaybackPlanResult.Available>(fixture.engine.offlinePlaybackPlan(row.identity)).plan
            reading.bytesRead = 0
            assertEquals(OfflinePlaybackVerification.Valid, fixture.engine.verifyOffline(plan))
            assertTrue(reading.bytesRead in 1..DOWNLOAD_VALIDATION_WINDOW_BYTES, "offline verification reads only its window")
        }
    }

    @Test
    fun aLargeFileWhoseLengthOnDiskDiffersFromTheExactLengthIsRejected() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val large = wav(DOWNLOAD_VALIDATION_WINDOW_BYTES.toInt() * 4)
        val row = fixture.engine.enqueue(request(declaredLength = null, container = AudioContainer.Wav))
        fixture.engine.writeCompletedTemporaryFile(row.downloadId, large)

        // The prefix is flawless; only the length on disk, beyond the window, betrays the truncation.
        assertIs<DownloadPromotionResult.Rejected>(
            fixture.engine.promote(
                row.downloadId,
                DownloadResponseMetadata("audio/wav", PlaybackContentLength.Exact(large.size + 1L)),
            ),
        )
        assertFalse(fixture.engine.destinationExists(row.downloadId))
    }

    @Test
    fun aFlacBehindAnId3TagLargerThanTheWindowIsStillRecognised() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val tagPayload = DOWNLOAD_VALIDATION_WINDOW_BYTES.toInt() * 2 + 17
        val flac = id3Header(tagPayload) + ByteArray(tagPayload) { 0x20 } + "fLaC".encodeToByteArray() + ByteArray(4_096)
        val row = fixture.engine.enqueue(
            DownloadRequest(
                identity = DownloadIdentity(SERVER_ID, "raw:flac", DownloadIdentity.ORIGINAL_PROFILE),
                expectedContainer = AudioContainer.Flac,
                declaredContentLength = null,
                serverSnapshot = DownloadServerSnapshot(1_000, null),
                credentialGeneration = 1,
                wallClockMilliseconds = NOW,
            ),
        )
        fixture.engine.writeCompletedTemporaryFile(row.downloadId, flac)

        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(
                row.downloadId,
                DownloadResponseMetadata("audio/flac", PlaybackContentLength.Exact(flac.size.toLong())),
            ),
        )
    }

    private fun wav(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }.also { bytes ->
        "RIFF".encodeToByteArray().copyInto(bytes, 0)
        "WAVE".encodeToByteArray().copyInto(bytes, 8)
    }

    /** An ID3v2.4 header declaring a [payload]-byte tag, its size in four 7-bit bytes. */
    private fun id3Header(payload: Int): ByteArray = "ID3".encodeToByteArray() + byteArrayOf(
        4, 0, 0,
        (payload shr 21 and 0x7F).toByte(),
        (payload shr 14 and 0x7F).toByte(),
        (payload shr 7 and 0x7F).toByte(),
        (payload and 0x7F).toByte(),
    )

    /** Counts every byte read through [source], so a test can bound what validation reads. */
    private class CountingFileSystem(delegate: FileSystem) : ForwardingFileSystem(delegate) {
        var bytesRead = 0L
        override fun source(file: Path): Source = object : ForwardingSource(super.source(file)) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, byteCount).also { if (it > 0) bytesRead += it }
        }
    }

    private fun seedEveryNonDownloadServerTable(fixture: Fixture) {
        val statements = listOf(
            "INSERT INTO mutation_outbox VALUES ('$SERVER_ID', 'target', 'starred', 'true', 1, $NOW)",
            "INSERT INTO resume_position VALUES ('$SERVER_ID', 'resume', 41)",
            "INSERT INTO scrobble_outbox(server_id, raw_id, session_start_wall_clock, created_at_wall_clock, attempt_count) VALUES ('$SERVER_ID', 'scrobble', $NOW, $NOW, 0)",
            "INSERT INTO queue_state(server_id, current_position, repeat_mode, shuffle_enabled) VALUES ('$SERVER_ID', NULL, 'off', 0)",
            "INSERT INTO active_queue VALUES (1, '$SERVER_ID')",
            "INSERT INTO queue_entry(server_id, queue_entry_id, raw_id, source_context_kind, source_context_raw_id, source_context_display_name, added_by, original_position, playback_position) VALUES ('$SERVER_ID', 'entry', 'track', 'library', NULL, 'Library', 'play_now', 0, 0)",
            "INSERT INTO music_folder VALUES ('$SERVER_ID', 'folder', 'Folder', 'folder-key', 7, NULL)",
            "INSERT INTO artist(server_id, raw_id, name, media_source_id, content_key, valid_from_generation, valid_to_generation) VALUES ('$SERVER_ID', 'artist', 'Artist', NULL, 'artist-key', 7, NULL)",
            "INSERT INTO album(server_id, raw_id, title, artist_name, artist_raw_id, year, duration_milliseconds, media_source_id, artwork_key, content_key, valid_from_generation, valid_to_generation) VALUES ('$SERVER_ID', 'album', 'Album', 'Artist', 'artist', NULL, 1000, NULL, NULL, 'album-key', 7, NULL)",
            "INSERT INTO track(server_id, raw_id, album_raw_id, title, artist_name, artist_raw_id, album_title, disc_number, track_number, duration_milliseconds, source_container, media_source_id, artwork_key, content_key, valid_from_generation, valid_to_generation) VALUES ('$SERVER_ID', 'track', 'album', 'Track', 'Artist', 'artist', 'Album', 1, 1, 1000, 'mp3', NULL, NULL, 'track-key', 7, NULL)",
            "INSERT INTO credit(server_id, seen_key, owner_kind, owner_raw_id, role, ordinal, name, artist_raw_id, content_key, valid_from_generation, valid_to_generation) VALUES ('$SERVER_ID', 'credit', 'track', 'track', 'artist', 0, 'Artist', 'artist', 'credit-key', 7, NULL)",
            "INSERT INTO playlist VALUES ('$SERVER_ID', 'playlist', 'Playlist', 'playlist-key', 7, NULL)",
            "INSERT INTO playlist_entry VALUES ('$SERVER_ID', 'playlist-entry', 'playlist', 0, 'track', 'playlist-entry-key', 7, NULL)",
            "INSERT INTO library_starred VALUES ('$SERVER_ID', 'track', 'track', 'starred-track', 7, NULL)",
            "INSERT INTO genre VALUES ('$SERVER_ID', 'Genre', 1, 1, 'genre-key', 7, NULL)",
            "INSERT INTO sync_checkpoint VALUES ('$SERVER_ID', 7, 'folders', 0, 1, '[]', 0, 0)",
            "INSERT INTO sync_seen VALUES ('$SERVER_ID', 7, 'folders', 'seen')",
            "INSERT INTO sync_generation VALUES (7, '$SERVER_ID', 'verified')",
            "INSERT INTO deletion_reconciliation VALUES ('$SERVER_ID', 7, 'deleted', 0, 0)",
        )
        statements.forEach { fixture.database.driver.execute(null, it, 0) }
    }

    private fun request(
        identity: DownloadIdentity = DownloadIdentity(
            SERVER_ID,
            OPAQUE_RAW_ID,
            DownloadIdentity.ORIGINAL_PROFILE,
        ),
        declaredLength: PlaybackContentLength? = PlaybackContentLength.Exact(MP3_BYTES.size.toLong()),
        container: AudioContainer = AudioContainer.Mp3,
    ): DownloadRequest = DownloadRequest(
        identity = identity,
        expectedContainer = container,
        declaredContentLength = declaredLength,
        serverSnapshot = DownloadServerSnapshot(
            durationMilliseconds = 1_000,
            sizeBytes = MP3_BYTES.size.toLong(),
        ),
        credentialGeneration = 1,
        wallClockMilliseconds = NOW,
    )

    private fun scheduleContext(
        diskBudgetBytes: Long = 1_000_000,
        playbackSessionActive: Boolean = false,
        activeTranscodes: ActiveTranscodeCounts = ActiveTranscodeCounts(),
        wallClockMilliseconds: Long = NOW,
    ): DownloadSchedulingContext = DownloadSchedulingContext(
        serverId = SERVER_ID,
        wallClockMilliseconds = wallClockMilliseconds,
        diskBudgetBytes = diskBudgetBytes,
        unknownLengthReservationBytes = 100_000,
        activeTranscodes = activeTranscodes,
        playbackSessionActive = playbackSessionActive,
    )

    /**
     * What the reader treats as on the device (§16.14): one server's tracks whose download is
     * complete, or stale and still playable -- never one queued, running or interrupted, and never
     * another server's.
     */
    @Test
    fun theReadersDownloadSourceIsTheServersCompleteAndStaleDownloads() = withFixture { fixture ->
        val queries = fixture.database.database.downloadsQueries
        fun row(server: String, rawId: String, state: String) {
            val id = "download-$server-$rawId"
            queries.insertDownload(server, rawId, "original", id, "$rawId.part", null)
            queries.insertDownloadPolicyState(server, rawId, "original", "mp3", null, null, 0, 0, NOW)
            queries.updateDownloadState(state, id)
        }
        row(SERVER_ID, "complete-track", "complete")
        row(SERVER_ID, "stale-track", "stale")
        row(SERVER_ID, "queued-track", "queued")
        row(SERVER_ID, "downloading-track", "downloading")
        row(SERVER_ID, "interrupted-track", "interrupted")
        row(OTHER_SERVER_ID, "other-server-track", "complete")

        val source = DownloadedTrackSource.fromDownloads(fixture.database.database)

        assertEquals(setOf("complete-track", "stale-track"), source.downloadedTrackRawIds(SERVER_ID))
        assertEquals(setOf("other-server-track"), source.downloadedTrackRawIds(OTHER_SERVER_ID))
        assertEquals(emptySet(), DownloadedTrackSource.None.downloadedTrackRawIds(SERVER_ID))
    }

    @Test
    fun missingOrTruncatedFileIsNeverReportedPlayableAndVerifyStoredFilesRepairsIt() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val missingRow = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "missing-track", "original")))
        fixture.engine.writeCompletedTemporaryFile(missingRow.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(missingRow.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
        )
        val truncatedRow = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "truncated-track", "original")))
        fixture.engine.writeCompletedTemporaryFile(truncatedRow.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(truncatedRow.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
        )

        val diskSource = DownloadedTrackSource.fromDownloads(
            fixture.database.database,
            fixture.root.toString(),
            FileSystem.SYSTEM,
        )
        assertEquals(setOf("missing-track", "truncated-track"), diskSource.downloadedTrackRawIds(SERVER_ID))

        // Delete one file and truncate the other behind the app's back.
        FileSystem.SYSTEM.delete(fixture.root / missingRow.fileRelativePath, mustExist = true)
        FileSystem.SYSTEM.write(fixture.root / truncatedRow.fileRelativePath) { write(MP3_BYTES.copyOf(3)) }

        // Even before verifyStoredFiles runs, DownloadedTrackSource never reports missing or truncated files playable.
        assertEquals(emptySet(), diskSource.downloadedTrackRawIds(SERVER_ID))
        assertEquals(emptySet(), diskSource.localTrackRawIds(SERVER_ID))

        val verification = fixture.engine.verifyStoredFiles(SERVER_ID, NOW + 1_000)
        assertEquals(setOf("missing-track", "truncated-track"), verification.missingFileRawIds)
        assertEquals(setOf(missingRow.downloadId, truncatedRow.downloadId), verification.missingDownloadIds)
        assertEquals(DownloadState.Interrupted, fixture.engine.record(missingRow.downloadId)?.state)
        assertEquals(DownloadState.Interrupted, fixture.engine.record(truncatedRow.downloadId)?.state)
        assertEquals(Long.MAX_VALUE, fixture.engine.record(missingRow.downloadId)?.retryNotBeforeWallClock)
        assertFalse(fixture.engine.destinationExists(truncatedRow.downloadId))

        // Manual retry clears backoff and re-queues immediately.
        fixture.engine.recordFailure(missingRow.downloadId, DomainError.Transport.Unreachable, NOW + 2_000)
        assertTrue((fixture.engine.record(missingRow.downloadId)?.retryNotBeforeWallClock ?: 0L) > NOW + 2_000)
        val retried = fixture.engine.prepareManualRetryIfNeeded(missingRow.identity, NOW + 3_000)
        assertEquals(DownloadState.Queued, retried?.state)
        assertNull(retried?.retryNotBeforeWallClock)
    }

    /**
     * The sweep is a size check, never a read of contents: a file at its recorded length is kept,
     * whatever its bytes; the listing names each file's path and length; and a run limited to the
     * files a platform's own size check failed repairs those alone.
     */
    @Test
    fun storedFileVerificationChecksSizeOnlyAndCanBeLimitedToListedFiles() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        fun promoted(rawId: String): DownloadRecord {
            val row = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, rawId, "original")))
            fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
            return assertIs<DownloadPromotionResult.Promoted>(
                fixture.engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
            ).record
        }
        val sameSize = promoted("same-size-track")
        val listedMissing = promoted("listed-missing-track")
        val unlistedMissing = promoted("unlisted-missing-track")

        val checks = fixture.engine.storedFileChecks(SERVER_ID).associateBy { it.downloadId }
        assertEquals(setOf(sameSize.downloadId, listedMissing.downloadId, unlistedMissing.downloadId), checks.keys)
        assertEquals((fixture.root / sameSize.fileRelativePath).toString(), checks.getValue(sameSize.downloadId).path)
        assertEquals(MP3_BYTES.size.toLong(), checks.getValue(sameSize.downloadId).exactByteLength)

        // Same length, other bytes: metadata cannot tell, and the sweep must not read the file.
        FileSystem.SYSTEM.write(fixture.root / sameSize.fileRelativePath) { write(ByteArray(MP3_BYTES.size)) }
        FileSystem.SYSTEM.delete(fixture.root / listedMissing.fileRelativePath, mustExist = true)
        FileSystem.SYSTEM.delete(fixture.root / unlistedMissing.fileRelativePath, mustExist = true)

        val limited = fixture.engine.verifyStoredFiles(SERVER_ID, NOW + 1_000, setOf(listedMissing.downloadId, sameSize.downloadId))
        assertEquals(setOf("listed-missing-track"), limited.missingFileRawIds)
        assertEquals(DownloadState.Complete, fixture.engine.record(sameSize.downloadId)?.state)
        assertEquals(DownloadState.Interrupted, fixture.engine.record(listedMissing.downloadId)?.state)
        assertEquals(DownloadState.Complete, fixture.engine.record(unlistedMissing.downloadId)?.state, "an unlisted file is left for the next sweep")

        val full = fixture.engine.verifyStoredFiles(SERVER_ID, NOW + 2_000)
        assertEquals(setOf("unlisted-missing-track"), full.missingFileRawIds)
        assertEquals(DownloadState.Complete, fixture.engine.record(sameSize.downloadId)?.state)
    }

    @Test
    fun relativePathResolvesAcrossSimulatedAppContainerUpdate() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "update-track", "original")))
        fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
        val promoted = assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
        ).record
        // Relative path must never embed the container directory path.
        assertFalse(promoted.fileRelativePath.contains('/'))

        // Simulate an app update relocating the container root to a brand-new UUID directory.
        val updatedRoot = FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
            "dulcet-download-updated-${secureRandomBytes(8).toLowerHex()}"
        try {
            FileSystem.SYSTEM.createDirectories(updatedRoot)
            val originalBytes = FileSystem.SYSTEM.read(fixture.root / promoted.fileRelativePath) { readByteArray() }
            FileSystem.SYSTEM.write(updatedRoot / promoted.fileRelativePath) { write(originalBytes) }

            val updatedFiles = DownloadFileStore(updatedRoot.toString(), FileSystem.SYSTEM)
            val updatedEngine = DownloadPolicyEngine(fixture.database.database, updatedFiles)
            val reconciled = updatedEngine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
            assertTrue(reconciled.missingFileRawIds.isEmpty())

            val plan = assertIs<OfflinePlaybackPlanResult.Available>(updatedEngine.offlinePlaybackPlan(row.identity)).plan
            assertTrue(plan.absolutePath.startsWith(updatedRoot.toString()))
            val loaded = assertIs<OfflinePlaybackLoadResult.Audio>(updatedEngine.loadOffline(plan))
            assertTrue(loaded.bytes.contentEquals(MP3_BYTES))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(updatedRoot, mustExist = false)
        }
    }

    @Test
    fun shortFileAndSubsonicErrorEnvelopeAreRejectedAndTemporaryFileIsDeleted() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val shortRow = fixture.engine.enqueue(
            request(
                identity = DownloadIdentity(SERVER_ID, "short-file", "original"),
                declaredLength = PlaybackContentLength.Exact(MP3_BYTES.size + 10L),
            ),
        )
        fixture.engine.writeCompletedTemporaryFile(shortRow.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Rejected>(
            fixture.engine.promote(
                shortRow.downloadId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size + 10L)),
            ),
        )
        assertFalse(fixture.engine.temporaryExists(shortRow.downloadId))
        assertFalse(fixture.engine.destinationExists(shortRow.downloadId))
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(fixture.engine.offlinePlaybackPlan(shortRow.identity))

        val errorRow = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "error-envelope", "original")))
        val subsonicError = """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"not found"}}}""".encodeToByteArray()
        fixture.engine.writeCompletedTemporaryFile(errorRow.downloadId, subsonicError)
        assertIs<DownloadPromotionResult.Rejected>(
            fixture.engine.promote(
                errorRow.downloadId,
                DownloadResponseMetadata("application/json", PlaybackContentLength.Exact(subsonicError.size.toLong())),
            ),
        )
        assertFalse(fixture.engine.temporaryExists(errorRow.downloadId))
        assertFalse(fixture.engine.destinationExists(errorRow.downloadId))
    }

    @Test
    fun reconcileReportsMissingFileRawIdsWhenRetainedDownloadDisappeared() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "vanished-on-relaunch", "original")))
        fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(
            fixture.engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
        )
        val mix = fixture.files.mixPath(row)
        FileSystem.SYSTEM.write(mix) { writeUtf8("old recording") }
        FileSystem.SYSTEM.delete(fixture.root / row.fileRelativePath, mustExist = true)

        val relaunched = DownloadPolicyEngine(fixture.database.database, fixture.files)
        val result = relaunched.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        assertEquals(setOf("vanished-on-relaunch"), result.missingFileRawIds)
        assertTrue(row.downloadId in result.interruptedRows)
        assertEquals(DownloadState.Interrupted, relaunched.record(row.downloadId)?.state)
        assertFalse(fixture.files.exists(mix))
        relaunched.prepareManualRetryIfNeeded(row.identity, NOW + 1)
        FileSystem.SYSTEM.write(mix) { writeUtf8("late delivery") }
        relaunched.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
        assertIs<DownloadPromotionResult.Promoted>(relaunched.promote(row.downloadId,
            DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))))
        assertFalse(fixture.files.exists(mix))
    }

    /** A launch goes by a finished file's length alone; damage of the same length is for playback to refuse. */
    @Test
    fun relaunchGoesByTheLengthOfAFinishedFileAndPlaybackStillReadsIt() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        fun promoted(rawId: String): DownloadRecord {
            val row = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, rawId, "original")))
            fixture.engine.writeCompletedTemporaryFile(row.downloadId, MP3_BYTES)
            return assertIs<DownloadPromotionResult.Promoted>(
                fixture.engine.promote(row.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
            ).record
        }
        val damaged = promoted("damaged-same-length")
        val truncated = promoted("truncated")
        FileSystem.SYSTEM.write(fixture.root / damaged.fileRelativePath) { write(ByteArray(MP3_BYTES.size)) }
        FileSystem.SYSTEM.write(fixture.root / truncated.fileRelativePath) { write(MP3_BYTES.copyOf(3)) }

        val relaunched = DownloadPolicyEngine(fixture.database.database, fixture.files)
        val result = relaunched.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        assertEquals(setOf("truncated"), result.missingFileRawIds)
        assertEquals(DownloadState.Complete, relaunched.record(damaged.downloadId)?.state)
        val plan = assertIs<OfflinePlaybackPlanResult.Available>(relaunched.offlinePlaybackPlan(damaged.identity)).plan
        assertEquals(OfflinePlaybackVerification.InvalidFile, relaunched.verifyOffline(plan))
    }

    @Test
    fun automaticDownloadsWaitForUnmeteredNetworkWhileExplicitStartsImmediately() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val policy = OfflineLibraryPolicy(fixture.database.database, fixture.engine)
        try {
            val autoMember = AutomaticDownloadMember(
                request = request(identity = DownloadIdentity(SERVER_ID, "auto-track", "original")),
                addedAtWallClock = NOW,
            )
            policy.reconcileAutomaticDownloads(SERVER_ID, listOf(autoMember))
            val autoRow = fixture.engine.record(autoMember.request.identity)!!

            // On expensive/constrained cellular network, automatic downloads wait for Wi-Fi.
            assertEquals(
                DownloadScheduleResult.WaitingForUnmeteredNetwork,
                fixture.engine.schedule(scheduleContext().copy(allowAutomaticDownloads = false)),
            )
            assertTrue(fixture.engine.isWaitingForUnmeteredNetwork(autoRow, allowAutomaticDownloads = false))
            assertEquals(1, policy.stats(SERVER_ID, allowAutomaticDownloads = false).waitingForWiFiAutomaticCount)

            // A download started by hand goes immediately on any network.
            val manual = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "manual-track", "original")))
            val startedManual = assertIs<DownloadScheduleResult.Start>(
                fixture.engine.schedule(scheduleContext().copy(allowAutomaticDownloads = false)),
            )
            assertEquals(manual.downloadId, startedManual.record.downloadId)

            // Remaining automatic download still waits until Wi-Fi (or cellular setting) is enabled.
            assertEquals(
                DownloadScheduleResult.WaitingForUnmeteredNetwork,
                fixture.engine.schedule(scheduleContext().copy(allowAutomaticDownloads = false)),
            )
            val startedAuto = assertIs<DownloadScheduleResult.Start>(
                fixture.engine.schedule(scheduleContext().copy(allowAutomaticDownloads = true)),
            )
            assertEquals(autoRow.downloadId, startedAuto.record.downloadId)
        } finally {
            policy.close()
        }
    }

    @Test
    fun repeatedDownloadFailuresAndRejectedResumeLoopsStopAtRetryCeiling() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))

        // 1. Repeated transport/server failures stop automatically at MAX_AUTOMATIC_RETRY_ATTEMPTS.
        val failing = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "failing-track", "original")))
        var now = NOW
        var attempts = 0
        repeat(20) {
            val scheduled = fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now))
            if (scheduled !is DownloadScheduleResult.Start) return@repeat
            attempts += 1
            val decision = fixture.engine.recordFailure(failing.downloadId, DomainError.Transport.Unreachable, now)!!
            if (decision.exhausted) {
                assertEquals(Long.MAX_VALUE, decision.retryAtWallClock)
            } else {
                now = decision.retryAtWallClock
            }
        }
        assertEquals(MAX_AUTOMATIC_RETRY_ATTEMPTS.toInt(), attempts)
        assertTrue(fixture.engine.isRetryExhausted(fixture.engine.record(failing.downloadId)!!))
        assertEquals(DownloadScheduleResult.NothingQueued, fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now + 86_400_000)))
        assertEquals(null, fixture.engine.nextRetryNotBefore(SERVER_ID))

        // Explicit manual retry resets attempts and schedules again.
        fixture.engine.prepareManualRetryIfNeeded(failing.identity, now + 10_000)
        assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now + 10_000)))
        fixture.engine.remove(failing.identity)

        // 2. Repeated rejected-resume loops also stop at MAX_AUTOMATIC_RETRY_ATTEMPTS instead of looping infinitely.
        val resuming = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "resume-loop", "original")))
        var resumeAttempts = 0
        repeat(20) {
            val scheduled = fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now + it * 1_000L))
            if (scheduled !is DownloadScheduleResult.Start) return@repeat
            resumeAttempts += 1
            fixture.engine.recordResumeData(resuming.downloadId, byteArrayOf(1, 2, 3), now + it * 1_000L)
            fixture.engine.rejectResumeData(resuming.downloadId, now + it * 1_000L)
        }
        assertEquals(MAX_AUTOMATIC_RETRY_ATTEMPTS.toInt(), resumeAttempts)
        assertTrue(fixture.engine.isRetryExhausted(fixture.engine.record(resuming.downloadId)!!))
        assertEquals(DownloadScheduleResult.NothingQueued, fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now + 86_400_000)))
    }

    @Test
    fun busyAndServiceUnavailableResponsesWaitWithoutSpendingRetries() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val row = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "busy-track", "original")))
        var now = NOW
        repeat(8) { index ->
            assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now)))
            val error = if (index % 2 == 0) DomainError.Server.Busy(10.minutes) else DomainError.Server.Unknown(503)
            val decision = fixture.engine.recordFailure(row.downloadId, error, now)!!
            assertFalse(decision.exhausted)
            assertEquals(0L, decision.attempt)
            val expectedDelay = if (index % 2 == 0) 5.minutes.inWholeMilliseconds else 5.seconds.inWholeMilliseconds
            assertEquals(now + expectedDelay, decision.retryAtWallClock)
            now = decision.retryAtWallClock
        }
        assertFalse(fixture.engine.isRetryExhausted(fixture.engine.record(row.downloadId)!!))
        assertIs<DownloadScheduleResult.Start>(fixture.engine.schedule(scheduleContext(wallClockMilliseconds = now)))
    }

    @Test
    fun removingRetainedDownloadDeletesUnpinnedLyricsButPreservesQueuePinnedLyrics() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val db = fixture.database.database

        fun seedLyrics(rawId: String) {
            db.lyricsCacheQueries.insertLyricsHeader(SERVER_ID, rawId, "songLyrics", NOW, 1, NOW, 0, 32)
            db.lyricsCacheQueries.insertLyricsLayer(SERVER_ID, rawId, 0, "en", 1, 0, null, null, null)
            db.lyricsCacheQueries.insertLyricsLine(SERVER_ID, rawId, 0, 0, 1000, "Hello offline lyrics")
        }

        val trackA = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "lyrics-track-a", "original")))
        seedLyrics("lyrics-track-a")
        val trackB = fixture.engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, "lyrics-track-b", "original")))
        seedLyrics("lyrics-track-b")
        db.seenCacheQueries.insertPin(SERVER_ID, "track", "lyrics-track-b", "queue")

        fixture.engine.remove(trackA.identity)
        assertEquals(null, db.lyricsCacheQueries.selectLyricsHeader(SERVER_ID, "lyrics-track-a").executeAsOneOrNull())

        fixture.engine.remove(trackB.identity)
        assertTrue(db.lyricsCacheQueries.selectLyricsHeader(SERVER_ID, "lyrics-track-b").executeAsOneOrNull() != null)

        // Removing automatic downloads via OfflineLibraryPolicy also deletes unpinned lyrics.
        val policy = OfflineLibraryPolicy(fixture.database.database, fixture.engine)
        try {
            policy.setAutomaticDownloadsEnabled(SERVER_ID, true)
            val autoIdentity = DownloadIdentity(SERVER_ID, "lyrics-track-auto", "original")
            policy.reconcileAutomaticDownloads(
                SERVER_ID,
                listOf(AutomaticDownloadMember(request(identity = autoIdentity), NOW)),
            )
            seedLyrics("lyrics-track-auto")
            policy.setAutomaticDownloadsEnabled(SERVER_ID, false)
            assertEquals(null, db.lyricsCacheQueries.selectLyricsHeader(SERVER_ID, "lyrics-track-auto").executeAsOneOrNull())

            // Deferred explicit removal of a currently playing track deletes unpinned lyrics once playback releases it.
            val playingIdentity = DownloadIdentity(SERVER_ID, "lyrics-track-playing", "original")
            val playing = fixture.engine.enqueue(request(identity = playingIdentity))
            fixture.engine.writeCompletedTemporaryFile(playing.downloadId, MP3_BYTES)
            assertIs<DownloadPromotionResult.Promoted>(
                fixture.engine.promote(playing.downloadId, DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(MP3_BYTES.size.toLong()))),
            )
            seedLyrics("lyrics-track-playing")
            policy.setProtectedIdentities(setOf(playingIdentity))
            val removal = policy.releaseExplicitDownloads(SERVER_ID, listOf("lyrics-track-playing"))
            assertEquals(setOf("lyrics-track-playing"), removal.deferredProtectedRawIds)
            assertTrue(db.lyricsCacheQueries.selectLyricsHeader(SERVER_ID, "lyrics-track-playing").executeAsOneOrNull() != null)
            policy.setProtectedIdentities(emptySet())
            assertEquals(null, db.lyricsCacheQueries.selectLyricsHeader(SERVER_ID, "lyrics-track-playing").executeAsOneOrNull())
        } finally {
            policy.close()
        }
    }

    @Test
    fun leavingWiFiFiveTimesKeepsAutomaticDownloadResumableWithZeroFailuresRecorded() = withFixture { fixture ->
        fixture.engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val policy = OfflineLibraryPolicy(fixture.database.database, fixture.engine)
        try {
            val autoMember = AutomaticDownloadMember(
                request = request(identity = DownloadIdentity(SERVER_ID, "auto-wifi-5x", "original")),
                addedAtWallClock = NOW,
            )
            policy.reconcileAutomaticDownloads(SERVER_ID, listOf(autoMember))

            // Leave Wi-Fi five times mid-transfer; every departure must preserve resume data,
            // keep the row resumable as Queued / WaitingForUnmeteredNetwork, and never increment retryAttempt.
            for (departure in 1..5) {
                val start = assertIs<DownloadScheduleResult.Start>(
                    fixture.engine.schedule(
                        scheduleContext(wallClockMilliseconds = NOW + departure * 1_000L)
                            .copy(allowAutomaticDownloads = true),
                    ),
                )
                assertEquals(0L, start.record.retryAttempt)
                val resumeBlob = "resume-chunk-$departure".encodeToByteArray()
                val paused = fixture.engine.pauseForUnmeteredNetwork(
                    downloadId = start.record.downloadId,
                    resumeData = resumeBlob,
                    wallClockMilliseconds = NOW + departure * 1_000L + 500L,
                )!!
                assertEquals(DownloadState.Queued, paused.state)
                assertEquals(0L, paused.retryAttempt)
                assertEquals(null, paused.retryNotBeforeWallClock)
                assertFalse(fixture.engine.isRetryExhausted(paused))
                assertTrue(fixture.engine.isWaitingForUnmeteredNetwork(paused, allowAutomaticDownloads = false))
                assertEquals(
                    DownloadScheduleResult.WaitingForUnmeteredNetwork,
                    fixture.engine.schedule(
                        scheduleContext(wallClockMilliseconds = NOW + departure * 1_000L + 600L)
                            .copy(allowAutomaticDownloads = false),
                    ),
                )
                val resume = assertIs<DownloadResumeDecision.Resume>(
                    fixture.engine.resumeDecision(start.record.downloadId, NOW + departure * 1_000L + 700L),
                )
                assertEquals(resumeBlob.decodeToString(), resume.data.decodeToString())
            }

            // Returning to Wi-Fi after five departures schedules and completes cleanly.
            val finalStart = assertIs<DownloadScheduleResult.Start>(
                fixture.engine.schedule(
                    scheduleContext(wallClockMilliseconds = NOW + 10_000L)
                        .copy(allowAutomaticDownloads = true),
                ),
            )
            assertEquals(0L, finalStart.record.retryAttempt)
            assertEquals(0, policy.stats(SERVER_ID, allowAutomaticDownloads = true).waitingForWiFiAutomaticCount)
        } finally {
            policy.close()
        }
    }

    @Test
    fun originalStreamCachePromotesValidatedFileAndFallsBackWhenInvalidOrTranscoded() = withFixture { fixture ->
        val engine = fixture.engine
        engine.reconcile(emptyList(), mapOf(SERVER_ID to 1L))
        val offline = OfflineLibraryPolicy(fixture.database.database, engine)
        val validRaw = "raw:cached-valid"
        val badRaw = "raw:cached-damaged"
        val transcodedRaw = "raw:cached-transcoded"
        val legacyRaw = "raw:cached-legacy"
        val sizeDiffersRaw = "raw:cached-size-differs"
        val unknownSizeRaw = "raw:cached-unknown-size"

        fun seedCacheProfile(rawId: String, profile: String, bytes: ByteArray): DownloadRecord {
            val id = DownloadIdentity(SERVER_ID, rawId, profile)
            val write = offline.beginCacheWrite(
                request(identity = id, declaredLength = PlaybackContentLength.Exact(bytes.size.toLong())),
                responseStatus = 200,
                rangeStart = 0,
            )!!
            assertTrue(offline.appendCacheWrite(write.writeId, bytes, 0))
            assertIs<DownloadPromotionResult.Promoted>(offline.finishCacheWrite(write.writeId,
                DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(bytes.size.toLong())), NOW))
            return engine.record(id)!!
        }

        fun seedCache(rawId: String, quality: StreamingQuality, bytes: ByteArray): DownloadRecord =
            seedCacheProfile(rawId, streamCacheProfile(AudioContainer.Mp3, quality), bytes)

        // 1. Valid whole original file in stream cache is taken over after scheduling (never moved).
        val validCache = seedCache(validRaw, StreamingQuality.Original, MP3_BYTES)
        val validDownload = engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, validRaw, DownloadIdentity.ORIGINAL_PROFILE)))
        val scheduledValid = assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext()))
        assertEquals(validDownload.downloadId, scheduledValid.record.downloadId)
        val promoted = assertIs<DownloadPromotionResult.Promoted>(engine.promoteFromOriginalStreamCache(validDownload.downloadId))
        assertEquals(DownloadState.Complete, promoted.record.state)
        assertEquals(MP3_BYTES.size.toLong(), promoted.record.exactByteLength)
        assertContentEquals(MP3_BYTES, fixture.files.readOrNull(fixture.files.destinationPath(promoted.record)))
        assertTrue(fixture.files.destinationExists(validCache), "cached source must remain intact in case playback is reading it")

        // 2. Damaged cached original fails validation and leaves the scheduled download ready to fetch as usual.
        val damagedCache = seedCache(badRaw, StreamingQuality.Original, MP3_BYTES)
        FileSystem.SYSTEM.write(fixture.files.destinationPath(damagedCache)) {
            write("not-audio".encodeToByteArray())
        }
        val badDownload = engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, badRaw, DownloadIdentity.ORIGINAL_PROFILE)))
        assertEquals(badDownload.downloadId, assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext())).record.downloadId)
        assertNull(engine.promoteFromOriginalStreamCache(badDownload.downloadId))
        assertEquals(DownloadState.Downloading, engine.record(badDownload.downloadId)?.state)
        assertFalse(fixture.files.temporaryExists(badDownload))

        // 3. A transcoded or legacy two-part stream-cache copy is never taken over as an original download.
        seedCache(transcodedRaw, StreamingQuality.Kbps192, MP3_BYTES)
        val transcodedDownload = engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, transcodedRaw, DownloadIdentity.ORIGINAL_PROFILE)))
        assertEquals(transcodedDownload.downloadId, assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext())).record.downloadId)
        assertNull(engine.promoteFromOriginalStreamCache(transcodedDownload.downloadId))
        assertEquals(DownloadState.Downloading, engine.record(transcodedDownload.downloadId)?.state)

        seedCacheProfile(legacyRaw, "stream:${AudioContainer.Mp3.name}", MP3_BYTES)
        val legacyDownload = engine.enqueue(request(identity = DownloadIdentity(SERVER_ID, legacyRaw, DownloadIdentity.ORIGINAL_PROFILE)))
        assertEquals(legacyDownload.downloadId, assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext())).record.downloadId)
        assertNull(engine.promoteFromOriginalStreamCache(legacyDownload.downloadId))
        assertEquals(DownloadState.Downloading, engine.record(legacyDownload.downloadId)?.state)

        // 4. A cached file whose length differs from the source's recorded size (or when no size is recorded) is skipped.
        seedCache(sizeDiffersRaw, StreamingQuality.Original, MP3_BYTES)
        val sizeDiffersRequest = request(identity = DownloadIdentity(SERVER_ID, sizeDiffersRaw, DownloadIdentity.ORIGINAL_PROFILE))
            .copy(serverSnapshot = DownloadServerSnapshot(1_000, MP3_BYTES.size.toLong() + 100L))
        val sizeDiffersDownload = engine.enqueue(sizeDiffersRequest)
        assertEquals(sizeDiffersDownload.downloadId, assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext())).record.downloadId)
        assertNull(engine.promoteFromOriginalStreamCache(sizeDiffersDownload.downloadId))
        assertEquals(DownloadState.Downloading, engine.record(sizeDiffersDownload.downloadId)?.state)

        seedCache(unknownSizeRaw, StreamingQuality.Original, MP3_BYTES)
        val unknownSizeRequest = request(identity = DownloadIdentity(SERVER_ID, unknownSizeRaw, DownloadIdentity.ORIGINAL_PROFILE))
            .copy(serverSnapshot = DownloadServerSnapshot(1_000, null))
        val unknownSizeDownload = engine.enqueue(unknownSizeRequest)
        assertEquals(unknownSizeDownload.downloadId, assertIs<DownloadScheduleResult.Start>(engine.schedule(scheduleContext())).record.downloadId)
        assertNull(engine.promoteFromOriginalStreamCache(unknownSizeDownload.downloadId))
        assertEquals(DownloadState.Downloading, engine.record(unknownSizeDownload.downloadId)?.state)
    }

    private fun withFixture(block: (Fixture) -> Unit) = withFixture(FileSystem.SYSTEM, block)

    private fun withFixture(fileSystem: FileSystem, block: (Fixture) -> Unit) {
        val database = DulcetDatabaseStore.open(createTestDriver())
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
            "dulcet-download-test-${secureRandomBytes(8).toLowerHex()}"
        val files = DownloadFileStore(root.toString(), fileSystem)
        val fixture = Fixture(database, files, DownloadPolicyEngine(database.database, files), root)
        try {
            block(fixture)
        } finally {
            database.close()
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    private data class Fixture(
        val database: DulcetDatabaseStore,
        val files: DownloadFileStore,
        val engine: DownloadPolicyEngine,
        val root: Path,
    )

    private companion object {
        const val SERVER_ID = "server:opaque"
        const val OTHER_SERVER_ID = "server:other"
        const val OPAQUE_RAW_ID = "raw:not-an-integer:01HXYZ"
        const val NOW = 1_800_000_000_000L
        val MP3_BYTES = byteArrayOf(
            'I'.code.toByte(),
            'D'.code.toByte(),
            '3'.code.toByte(),
            4,
            0,
            0,
        )
    }
}
