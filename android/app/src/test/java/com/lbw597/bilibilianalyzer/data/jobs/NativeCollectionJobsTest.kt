package com.lbw597.bilibilianalyzer.data.jobs

import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.MobileReportEncoder
import com.lbw597.bilibilianalyzer.data.analytics.CollectedVideoAnalysis
import com.lbw597.bilibilianalyzer.data.analytics.VideoAnalyzer
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionResult
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionStrategy
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionIncompleteException
import com.lbw597.bilibilianalyzer.data.collector.CollectionIncompleteReason
import com.lbw597.bilibilianalyzer.data.collector.CollectorRequestFailure
import com.lbw597.bilibilianalyzer.data.collector.CommentPageCheckpoint
import com.lbw597.bilibilianalyzer.data.collector.FileCommentPageCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.CollectionCompleteness
import com.lbw597.bilibilianalyzer.data.collector.CollectedDanmaku
import com.lbw597.bilibilianalyzer.data.collector.FileDanmakuSegmentCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.DanmakuSegmentCheckpointStore
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import com.lbw597.bilibilianalyzer.data.remote.BilibiliApi
import com.lbw597.bilibilianalyzer.data.remote.BilibiliApiTransport
import com.lbw597.bilibilianalyzer.data.remote.BilibiliHttpResponse
import com.lbw597.bilibilianalyzer.data.store.MobileReportStore
import androidx.work.Data
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class NativeCollectionJobsTest {
    @Test
    fun requestBudgetIsOptionalValidatedAndWorkerInputDefaultsLegacyRequestsToOneHundred() {
        val defaultRequest = NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME)
        assertEquals(100, defaultRequest.maxCommentPagesPerSort)
        listOf(20, 50, 100).forEach { budget ->
            assertEquals(budget, NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME,
                maxCommentPagesPerSort = budget).maxCommentPagesPerSort)
        }
        assertThrows(InvalidCollectionRequestException::class.java) {
            NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME, maxCommentPagesPerSort = 25)
        }

        fun legacyOrBudgetedInput(budget: Int? = null) = Data.Builder()
            .putLong(NativeCollectionRequest.KEY_SERIES_NUMBER, Long.MIN_VALUE)
            .putInt(NativeCollectionRequest.KEY_MAX_VIDEOS, 1)
            .putString(NativeCollectionRequest.KEY_STRATEGY, NativeCommentStrategy.TIME.code)
            .putLong(NativeCollectionRequest.KEY_DIRECT_AID, 8L)
            .apply {
                if (budget != null) putInt(NativeCollectionRequest.KEY_MAX_COMMENT_PAGES_PER_SORT, budget)
            }.build()

        assertEquals(100, NativeCollectionJobs.requestFrom(legacyOrBudgetedInput()).maxCommentPagesPerSort)
        assertEquals(50, NativeCollectionJobs.requestFrom(legacyOrBudgetedInput(50)).maxCommentPagesPerSort)
    }

    @Test
    fun budgetIsForwardedToBackendAndIncludedInCheckpointFingerprint() = runBlocking {
        val backend = FakeBackend()
        NativeCollectionRunner(backend) { "budget-key" }
            .run(NativeCollectionRequest(389, 3, NativeCommentStrategy.MAXIMIZED,
                maxCommentPagesPerSort = 50))
        assertEquals(listOf(50, 50, 50), backend.receivedCommentPageBudgets)

        val video = WeeklyVideo(8, "BV18", 8, "synthetic", "synthetic", 9,
            100, 0, 0, 0, 0, 0, 0, 120, "", 0)
        val base = NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME, maxCommentPagesPerSort = 20)
        val otherBudget = base.copy(maxCommentPagesPerSort = 50)
        assertTrue(nativeCollectionFingerprint(base, listOf(video)) !=
            nativeCollectionFingerprint(otherBudget, listOf(video)))
        assertEquals(
            nativeCollectionFingerprint(NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME), listOf(video)),
            nativeCollectionFingerprint(NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME,
                maxCommentPagesPerSort = 100), listOf(video)),
        )
    }

    @Test
    fun onlyTimeAndMaximizedStrategiesApplyBudgetAndFullIgnoresIt() {
        listOf(20, 50, 100).forEach { budget ->
            assertEquals(budget, commentPageBudgetForStrategy(NativeCommentStrategy.TIME, budget))
            assertEquals(budget, commentPageBudgetForStrategy(NativeCommentStrategy.MAXIMIZED, budget))
            assertNull(commentPageBudgetForStrategy(NativeCommentStrategy.FULL, budget))
        }
    }

    @Test
    fun validatesExclusiveDirectVideoAndSeriesInputs() {
        assertThrows(InvalidCollectionRequestException::class.java) {
            NativeCollectionRequest(389, 5, NativeCommentStrategy.TIME, directAid = 123)
        }
        assertThrows(InvalidCollectionRequestException::class.java) {
            NativeCollectionRequest(null, 0, NativeCommentStrategy.TIME)
        }
        assertThrows(InvalidCollectionRequestException::class.java) {
            NativeCollectionRequest(null, 1, NativeCommentStrategy.TIME, directAid = -1)
        }
        assertEquals(123L, NativeCollectionRequest(null, 1, NativeCommentStrategy.TIME, 123).directAid)
    }

    @Test
    fun savesCompletedVideosAsPartialReportWhenLaterVideoFails() = runBlocking {
        val saved = mutableListOf<MobileReport>()
        val backend = FakeBackend(failAid = 2)
        val runner = NativeCollectionRunner(backend) { report -> saved += report; "stored-key" }

        val result = runner.run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

        assertEquals(1, result.completedVideos)
        assertEquals(3, result.plannedVideos)
        assertEquals(NativeCollectionFailure.NETWORK, result.failure)
        assertEquals("stored-key", result.reportStorageKey)
        assertEquals("partial", saved.single().collectorStatus)
        assertEquals(1L, saved.single().summary.videos)
    }

    @Test
    fun directAidCollectionDoesNotRequestAWeeklySeries() = runBlocking {
        val backend = FakeBackend()
        val result = NativeCollectionRunner(backend) { "single-key" }
            .run(NativeCollectionRequest(null, 20, NativeCommentStrategy.FULL, directAid = 8))
        assertEquals(0, backend.seriesCalls)
        assertEquals(listOf(8L), backend.directRequests)
        assertEquals(1, result.plannedVideos)
        assertNull(result.report.seriesNumber)
        assertNull(result.failure)
        assertEquals("complete", result.report.collectorStatus)
    }

    @Test
    fun cancellationPersistsPartialReportThenPropagatesCancellation() = runBlocking {
        val saved = mutableListOf<MobileReport>()
        val backend = FakeBackend(cancelAid = 2)
        val runner = NativeCollectionRunner(backend) { report -> saved += report; "cancelled-key" }
        try {
            runner.run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))
            throw AssertionError("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(1L, saved.single().summary.videos)
            assertEquals("partial", saved.single().collectorStatus)
        }
    }

    @Test
    fun rerunWithSameWorkIdSkipsCheckpointedVideosAndClearsAfterCompletion() = runBlocking {
        val workId = UUID.randomUUID()
        val checkpoints = InMemoryCheckpointStore()
        val firstBackend = FakeBackend(failAid = 2)
        val first = NativeCollectionRunner(firstBackend, { "first-key" }, checkpoints, workId)
            .run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

        assertEquals(1, first.completedVideos)
        assertEquals(listOf(1L, 2L), firstBackend.collected)
        assertTrue(checkpoints.current != null)

        val secondBackend = FakeBackend()
        val second = NativeCollectionRunner(secondBackend, { "second-key" }, checkpoints, workId)
            .run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

        assertEquals(3, second.completedVideos)
        assertEquals("complete", second.report.collectorStatus)
        assertEquals(listOf(2L, 3L), secondBackend.collected)
        assertNull(checkpoints.current)
    }

    @Test
    fun savedCompleteReportCanBeReplayedAfterProcessDeathBeforeRunnerClearsCheckpoint() = runBlocking {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("complete-report-before-clear-test").toFile()
        try {
            val checkpointDirectory = temp.resolve("checkpoints")
            val checkpointStore = FileNativeCollectionCheckpointStore(checkpointDirectory)
            val reportStore = MobileReportStore(temp.resolve("reports"))
            var simulateProcessDeath = true
            val sink = NativeCollectionReportSink { report ->
                val stored = reportStore.save(MobileReportEncoder.encode(report))
                if (simulateProcessDeath) {
                    simulateProcessDeath = false
                    throw AssertionError("simulated process death after durable report save")
                }
                stored.storageKey
            }
            val request = NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME)
            val firstBackend = FakeBackend()

            assertThrows(AssertionError::class.java) {
                runBlocking {
                    NativeCollectionRunner(firstBackend, checkpointStore, workId, sink = sink).run(request)
                }
            }

            val firstStored = reportStore.list().single()
            val firstBytes = MobileReportEncoder.encode(reportStore.load(firstStored.storageKey))
            assertEquals(completedReportId(workId), firstStored.reportId)
            assertTrue(checkpointDirectory.resolve("$workId.checkpoint.tsv").isFile)

            val retryBackend = FakeBackend()
            val retried = NativeCollectionRunner(retryBackend, FileNativeCollectionCheckpointStore(checkpointDirectory), workId, sink = sink)
                .run(request)

            assertNull(retried.failure)
            assertEquals(listOf(1L, 2L, 3L), firstBackend.collected)
            assertTrue(retryBackend.collected.isEmpty())
            assertEquals(1, reportStore.list().size)
            assertEquals(firstStored.storageKey, retried.reportStorageKey)
            assertEquals(completedReportId(workId), retried.report.reportId)
            assertEquals("android-work-run-$workId", retried.report.sourceRunId)
            assertArrayEquals(firstBytes, MobileReportEncoder.encode(retried.report))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun completedReportLookupBuildsWorkerSuccessAfterRunnerClearedCheckpoint() = runBlocking {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("complete-report-before-worker-success-test").toFile()
        try {
            val checkpointDirectory = temp.resolve("checkpoints")
            val reportStore = MobileReportStore(temp.resolve("reports"))
            val checkpointStore = FileNativeCollectionCheckpointStore(checkpointDirectory)
            val result = NativeCollectionRunner(
                backend = FakeBackend(),
                checkpointStore = checkpointStore,
                workId = workId,
                sink = { report -> reportStore.save(MobileReportEncoder.encode(report)).storageKey },
            ).run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

            assertNull(result.failure)
            assertFalse(checkpointDirectory.resolve("$workId.checkpoint.tsv").exists())

            // This is the Worker-start path after the Runner committed its report and cleared
            // the checkpoint, but before WorkManager persisted Result.success.
            val restored = reportStore.findCompletedCollection(
                completedReportId(workId),
                "android-work-run-$workId",
            )
            assertTrue(restored != null)
            val output = completedReportSuccessData(restored!!.report, restored.metadata.storageKey)
            assertEquals(restored.metadata.storageKey, output.getString(NativeCollectionJobs.OUTPUT_REPORT_STORAGE_KEY))
            assertEquals(3, output.getInt(NativeCollectionJobs.PROGRESS_COMPLETED, -1))
            assertEquals(3, output.getInt(NativeCollectionJobs.PROGRESS_PLANNED, -1))
            assertFalse(output.getBoolean(NativeCollectionJobs.OUTPUT_RETRYABLE, true))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun emptySuccessfulCollectionUsesStableUnknownReportForWorkerResume() = runBlocking {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("empty-complete-report-resume-test").toFile()
        try {
            val reportStore = MobileReportStore(temp.resolve("reports"))
            val emptyBackend = object : NativeCollectionBackend {
                override suspend fun latestSeries(): com.lbw597.bilibilianalyzer.data.remote.WeeklySeries? = null
                override suspend fun seriesInfo(number: Long): com.lbw597.bilibilianalyzer.data.remote.WeeklySeries? = null
                override suspend fun listVideos(number: Long) = emptyList<com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo>()
                override suspend fun videoByAid(aid: Long): com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo =
                    throw AssertionError("direct aid is not used")
                override suspend fun collectVideo(
                    video: com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo,
                    strategy: NativeCommentStrategy,
                    onStage: suspend (String) -> Unit,
                ): CollectedVideoAnalysis = throw AssertionError("empty collection must not fetch a video")
            }
            val result = NativeCollectionRunner(
                backend = emptyBackend,
                workId = workId,
                sink = { report -> reportStore.save(MobileReportEncoder.encode(report)).storageKey },
            ).run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

            assertNull(result.failure)
            assertEquals("unknown", result.report.collectorStatus)
            assertEquals(completedReportId(workId), result.report.reportId)
            val restored = reportStore.findCompletedCollection(
                completedReportId(workId),
                "android-work-run-$workId",
            )
            assertTrue(restored != null)
            val output = completedReportSuccessData(restored!!.report, restored.metadata.storageKey)
            assertEquals(0, output.getInt(NativeCollectionJobs.PROGRESS_COMPLETED, -1))
            assertEquals(0, output.getInt(NativeCollectionJobs.PROGRESS_PLANNED, -1))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun originalCheckpointAwarePositionalRunnerConstructorRemainsAvailable() = runBlocking {
        val result = NativeCollectionRunner(
            FakeBackend(),
            EmptyNativeCollectionCheckpointStore,
            null,
            NativeCollectionReportSink { "compat-key" },
        ).run(NativeCollectionRequest(null, 1, NativeCommentStrategy.TIME, directAid = 8))

        assertEquals("compat-key", result.reportStorageKey)
        assertNull(result.failure)
    }

    @Test
    fun fileCheckpointRoundTripIsFingerprintBoundAndStoresOnlyBoundedReportProjection() = runBlocking {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("native-checkpoint-test").toFile()
        try {
            val backend = FakeBackend(failAid = 2)
            val result = NativeCollectionRunner(backend, { "stored-key" }, EmptyNativeCollectionCheckpointStore, null)
                .run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))
            val store = FileNativeCollectionCheckpointStore(temp)
            val fingerprint = "a".repeat(64)
            assertEquals(389L, result.report.seriesNumber)
            assertEquals(1L, result.report.completedVideos)
            assertEquals(3L, result.report.plannedVideos)
            assertEquals("BV11", result.report.videos.single().bvid)
            store.save(workId, NativeCollectionCheckpoint(fingerprint, setOf(1L), result.report))

            // Recreate the store to exercise the payload that a restarted worker reads from disk.
            val reopened = FileNativeCollectionCheckpointStore(temp)
            val loaded = reopened.load(workId, fingerprint)
            assertEquals(setOf(1L), loaded?.completedAids)
            assertEquals(result.report, loaded?.report)
            assertNull(reopened.load(workId, "b".repeat(64)))
            assertNull(reopened.load(UUID.randomUUID(), fingerprint))
            store.clear(workId)
            assertNull(reopened.load(workId, fingerprint))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun fileCheckpointRejectsCorruptAndOversizedPayloadsWithoutAffectingOtherWorkIds() = runBlocking {
        val firstWorkId = UUID.randomUUID()
        val secondWorkId = UUID.randomUUID()
        val temp = Files.createTempDirectory("native-checkpoint-corruption-test").toFile()
        try {
            val result = NativeCollectionRunner(FakeBackend(failAid = 2)) { "stored-key" }
                .run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))
            val fingerprint = "c".repeat(64)
            val checkpoint = NativeCollectionCheckpoint(fingerprint, setOf(1L), result.report)
            val store = FileNativeCollectionCheckpointStore(temp)
            store.save(firstWorkId, checkpoint)
            store.save(secondWorkId, checkpoint)

            val firstPath = temp.toPath().resolve("$firstWorkId.checkpoint.tsv")
            Files.write(firstPath, "truncated-checkpoint".toByteArray())

            assertNull(store.load(firstWorkId, fingerprint))
            assertEquals(checkpoint, store.load(secondWorkId, fingerprint))

            Files.write(firstPath, ByteArray(16 * 1024 * 1024 + 1))

            assertNull(store.load(firstWorkId, fingerprint))
            assertEquals(checkpoint, store.load(secondWorkId, fingerprint))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun segmentCheckpointIsClearedOnlyAfterCompleteSuccessfulWorkerResult() {
        val workId = UUID.randomUUID()
        val store = RecordingSegmentCheckpointStore()

        assertFalse(clearDanmakuSegmentCheckpointOnSuccess(
            store, workId, NativeCollectionFailure.NETWORK, completedVideos = 2, plannedVideos = 2,
        ))
        assertFalse(clearDanmakuSegmentCheckpointOnSuccess(
            store, workId, NativeCollectionFailure.CANCELLED, completedVideos = 1, plannedVideos = 2,
        ))
        assertFalse(clearDanmakuSegmentCheckpointOnSuccess(
            store, workId, NativeCollectionFailure.STORAGE, completedVideos = 2, plannedVideos = 2,
        ))
        assertFalse(clearDanmakuSegmentCheckpointOnSuccess(
            store, workId, failure = null, completedVideos = 1, plannedVideos = 2,
        ))
        assertTrue(clearDanmakuSegmentCheckpointOnSuccess(
            store, workId, failure = null, completedVideos = 2, plannedVideos = 2,
        ))
        assertEquals(listOf(workId), store.cleared)
    }

    @Test
    fun explicitCancellationClearsNativeCheckpointEvenIfWorkerHasNotStarted() {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("explicit-cancel-checkpoint-test").toFile()
        try {
            val segments = FileDanmakuSegmentCheckpointStore(temp)
            val native = RecordingNativeCheckpointStore()
            segments.cancel(workId)

            assertTrue(clearExplicitCancellationCheckpoints(segments, native, workId))
            assertEquals(listOf(workId), native.cleared)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun explicitCancellationTombstoneClearsCommentPageCheckpointButSystemStopPreservesIt() {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("explicit-comment-cancel-test").toFile()
        try {
            val segments = FileDanmakuSegmentCheckpointStore(temp.resolve("segments"))
            val native = RecordingNativeCheckpointStore()
            val comments = FileCommentPageCheckpointStore(temp.resolve("comments"))
            val checkpoint = CommentPageCheckpoint(
                nextCursor = 10,
                reportedTotal = 2,
                pagesFetched = 1,
                endedExplicitly = false,
                comments = listOf(com.lbw597.bilibilianalyzer.data.collector.CollectedComment(
                    1, 100, 20, "name", "synthetic", 1, 1, 0,
                )),
            )
            assertTrue(comments.save(workId, 100, 1, 2, checkpoint))

            assertFalse(clearExplicitCancellationCheckpoints(segments, native, workId, comments))
            assertEquals(checkpoint.comments.single().content,
                comments.load(workId, 100, 1, 2)?.comments?.single()?.content)

            comments.cancel(workId)
            assertTrue(clearExplicitCancellationCheckpoints(segments, native, workId, comments))
            assertNull(comments.load(workId, 100, 1, 2))
            assertEquals(listOf(workId), native.cleared)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun onlyNetworkAndRateLimitFailuresRetryAtMostThreeTotalAttempts() {
        assertTrue(shouldRetryNativeCollection(NativeCollectionFailure.NETWORK, runAttemptCount = 0))
        assertTrue(shouldRetryNativeCollection(NativeCollectionFailure.RATE_LIMITED, runAttemptCount = 1))
        assertFalse(shouldRetryNativeCollection(NativeCollectionFailure.NETWORK, runAttemptCount = 2))
        assertFalse(shouldRetryNativeCollection(NativeCollectionFailure.AUTHENTICATION, runAttemptCount = 0))
        assertFalse(shouldRetryNativeCollection(NativeCollectionFailure.COLLECTION_INCOMPLETE, runAttemptCount = 0))
    }

    @Test
    fun completedReportLookupRetriesOnlyBeforeTheThirdTotalAttempt() {
        assertTrue(shouldRetryCompletedReportLookup(runAttemptCount = 0))
        assertTrue(shouldRetryCompletedReportLookup(runAttemptCount = 1))
        assertFalse(shouldRetryCompletedReportLookup(runAttemptCount = 2))
    }

    @Test
    fun transientRetryKeepsSegmentReportCheckpointWithoutSavingDuplicatePartialReports() = runBlocking {
        val workId = UUID.randomUUID()
        val checkpoints = InMemoryCheckpointStore()
        val storedReports = mutableListOf<MobileReport>()
        val firstBackend = FakeBackend(failAid = 2)
        val first = NativeCollectionRunner(
            backend = firstBackend,
            checkpointStore = checkpoints,
            workId = workId,
            shouldPersistReport = { failure, _, _ -> !shouldRetryNativeCollection(failure, runAttemptCount = 0) },
            sink = { report -> storedReports += report; "first-key" },
        ).run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

        assertEquals(NativeCollectionFailure.NETWORK, first.failure)
        assertNull(first.reportStorageKey)
        assertTrue(checkpoints.current != null)
        assertTrue(storedReports.isEmpty())

        val secondBackend = FakeBackend()
        val second = NativeCollectionRunner(
            backend = secondBackend,
            checkpointStore = checkpoints,
            workId = workId,
            shouldPersistReport = { failure, _, _ -> !shouldRetryNativeCollection(failure, runAttemptCount = 1) },
            sink = { report -> storedReports += report; "second-key" },
        ).run(NativeCollectionRequest(389, 3, NativeCommentStrategy.TIME))

        assertNull(second.failure)
        assertEquals(listOf(2L, 3L), secondBackend.collected)
        assertEquals(1, storedReports.size)
        assertEquals("complete", storedReports.single().collectorStatus)
    }

    @Test
    fun exhaustedCommentTransportAndRateLimitsKeepTheirRetryableFailureTypes() = runBlocking {
        val cases = listOf(
            CollectorRequestFailure.TRANSPORT to NativeCollectionFailure.NETWORK,
            CollectorRequestFailure.RATE_LIMIT_412 to NativeCollectionFailure.RATE_LIMITED,
            CollectorRequestFailure.BLOCKED_403 to NativeCollectionFailure.RATE_LIMITED,
        )
        for ((requestFailure, expected) in cases) {
            val error = CommentCollectionIncompleteException(
                CollectionIncompleteReason.RETRIES_EXHAUSTED, 1, requestFailure,
            )
            val result = NativeCollectionRunner(FakeBackend(collectionError = error)) { "partial-key" }
                .run(NativeCollectionRequest(null, 1, NativeCommentStrategy.FULL, directAid = 8))
            assertEquals(expected, result.failure)
            assertTrue(shouldRetryNativeCollection(result.failure, runAttemptCount = 0))
        }
        val storageError = CommentCollectionIncompleteException(CollectionIncompleteReason.CHECKPOINT_WRITE_FAILED, 1)
        val storageResult = NativeCollectionRunner(FakeBackend(collectionError = storageError)) { "partial-key" }
            .run(NativeCollectionRequest(null, 1, NativeCommentStrategy.FULL, directAid = 8))
        assertEquals(NativeCollectionFailure.STORAGE, storageResult.failure)
        assertFalse(shouldRetryNativeCollection(storageResult.failure, runAttemptCount = 0))
    }

    @Test
    fun backendKeepsCompletedCommentPagesUntilTheWorkerHasPersistedTheReport() = runBlocking {
        val workId = UUID.randomUUID()
        val temp = Files.createTempDirectory("backend-comment-checkpoint-retention-test").toFile()
        try {
            val comments = FileCommentPageCheckpointStore(temp)
            val checkpoint = CommentPageCheckpoint(null, 0, 1, true, emptyList())
            assertTrue(comments.save(workId, 100, 1, 2, checkpoint))
            val transport = BilibiliApiTransport { path, _, _ ->
                BilibiliHttpResponse(200, when (path) {
                    "/x/frontend/finger/spi" -> """{"code":0,"data":{"b_3":"synthetic-device"}}"""
                    "/x/web-interface/nav" -> """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/abcdefghijklmnopqrstuvwxyz123456.png","sub_url":"https://i0.hdslb.com/ZYXWVUTSRQPONMLKJIHGFEDCBA654321.png"}}}"""
                    "/x/web-interface/view" -> """{"code":0,"data":{"aid":100,"bvid":"BV1100","title":"synthetic","duration":0,"owner":{"mid":9,"name":"synthetic"},"stat":{},"pages":[]}}"""
                    else -> throw AssertionError("Unexpected endpoint: $path")
                })
            }
            val backend = BilibiliNativeCollectionBackend(
                BilibiliApi(null, transport), segmentWorkId = workId, commentCheckpointStore = comments,
            )
            val video = WeeklyVideo(100, "BV1100", 0, "synthetic", "synthetic", 9,
                0, 0, 0, 0, 0, 0, 0, 0, "", 0)

            backend.collectVideo(video, NativeCommentStrategy.FULL) { }

            assertEquals(checkpoint, FileCommentPageCheckpointStore(temp).load(workId, 100, 1, 2))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun progressNeverExposesSecretOrCommentText() = runBlocking {
        val progress = mutableListOf<NativeCollectionProgress>()
        NativeCollectionRunner(FakeBackend()) { "progress-key" }
            .run(NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME)) { progress += it }
        assertTrue(progress.isNotEmpty())
        assertTrue(progress.any { it.stageCode == "listing" })
        assertTrue(progress.any { it.stageCode == "video_saved" })
        assertTrue(progress.any { it.stageCode == "saving_report" })
        assertEquals(100, progress.last().percent())
        assertTrue(progress.all { it.completedVideos in 0..it.plannedVideos })
    }

    @Test
    fun weightedProgressFollowsPageSegmentAndAnalysisWorkAndReservesSaveCompletion() {
        val details = NativeCollectionProgress(0, 1, 1, "details")
        val comments = NativeCollectionProgress(0, 1, 1, "comments:10/20")
        val danmaku = NativeCollectionProgress(0, 1, 1, "danmaku:3/4")
        val danmakuDone = NativeCollectionProgress(0, 1, 1, "danmaku_done")
        val analysis = NativeCollectionProgress(0, 1, 1, "analysis:2/4")
        val videoSaved = NativeCollectionProgress(1, 1, 1, "video_saved")
        val complete = NativeCollectionProgress(1, 1, 1, "complete")

        assertEquals(0, details.percent())
        assertTrue(details.percent() < comments.percent())
        assertTrue(comments.percent() < danmaku.percent())
        assertTrue(danmaku.percent() < danmakuDone.percent())
        assertTrue(danmaku.percent() < analysis.percent())
        assertEquals(99, videoSaved.percent())
        assertEquals(100, complete.percent())
        assertFalse(NativeCollectionProgress(0, 1, 1, "comments:1/0").isDeterminate())
    }

    @Test
    fun workProgressWritesStageTransitionsMilestonesAndCompletionWithinBoundedCadence() {
        val initial = NativeCollectionProgress(0, 1, 1, "comments:1/40")
        val nextPage = NativeCollectionProgress(0, 1, 1, "comments:2/40")
        val milestone = NativeCollectionProgress(0, 1, 1, "comments:5/40")
        val nextStage = NativeCollectionProgress(0, 1, 1, "danmaku:1/20")
        val stageCompleted = NativeCollectionProgress(0, 1, 1, "danmaku_done")
        val complete = NativeCollectionProgress(1, 1, 1, "complete")

        assertTrue(shouldPublishNativeCollectionProgress(null, initial, 10_000, 0))
        assertFalse(shouldPublishNativeCollectionProgress(initial, nextPage, 11_000, 10_000))
        assertTrue(shouldPublishNativeCollectionProgress(initial, milestone, 12_000, 10_000))
        assertTrue(shouldPublishNativeCollectionProgress(initial, nextStage, 10_100, 10_000))
        assertTrue(shouldPublishNativeCollectionProgress(nextStage, stageCompleted, 10_100, 10_000))
        assertTrue(shouldPublishNativeCollectionProgress(initial, complete, 10_100, 10_000))
    }

    private class FakeBackend(
        private val failAid: Long? = null,
        private val cancelAid: Long? = null,
        private val collectionError: Exception? = null,
    ) : NativeCollectionBackend {
        var seriesCalls = 0
        val receivedCommentPageBudgets = mutableListOf<Int>()
        val directRequests = mutableListOf<Long>()
        val collected = mutableListOf<Long>()
        override suspend fun latestSeries(): WeeklySeries? { seriesCalls++; return WeeklySeries(389, "合成期", "") }
        override suspend fun seriesInfo(number: Long): WeeklySeries? { seriesCalls++; return WeeklySeries(number, "合成期", "") }
        override suspend fun listVideos(number: Long): List<WeeklyVideo> = listOf(video(1), video(2), video(3))
        override suspend fun videoByAid(aid: Long): WeeklyVideo { directRequests += aid; return video(aid) }
        override suspend fun collectVideo(
            video: WeeklyVideo,
            strategy: NativeCommentStrategy,
            maxCommentPagesPerSort: Int,
            onStage: suspend (String) -> Unit,
        ): CollectedVideoAnalysis {
            receivedCommentPageBudgets += maxCommentPagesPerSort
            return collectVideo(video, strategy, onStage)
        }
        override suspend fun collectVideo(video: WeeklyVideo, strategy: NativeCommentStrategy, onStage: suspend (String) -> Unit): CollectedVideoAnalysis {
            collected += video.aid
            if (video.aid == failAid) throw IOException("unexposed transport failure")
            if (video.aid == cancelAid) throw CancellationException("unexposed cancellation")
            collectionError?.let { throw it }
            onStage("comments")
            return CollectedVideoAnalysis(video, VideoAnalyzer.analyze(emptyList(), emptyList(), 120),
                CommentCollectionResult(emptyList(), 0, CommentCollectionStrategy.TIME, CollectionCompleteness.COMPLETE, emptyList()))
        }

        private fun video(aid: Long) = WeeklyVideo(aid, "BV1" + aid, aid, "合成视频", "合成UP主", 9,
            100, 0, 0, 0, 0, 0, 0, 120, "", 0)
    }

    private class InMemoryCheckpointStore : NativeCollectionCheckpointStore {
        var current: NativeCollectionCheckpoint? = null
        override fun load(workId: UUID, fingerprint: String): NativeCollectionCheckpoint? =
            current?.takeIf { it.fingerprint == fingerprint }
        override fun save(workId: UUID, checkpoint: NativeCollectionCheckpoint) { current = checkpoint }
        override fun clear(workId: UUID) { current = null }
    }

    private class RecordingSegmentCheckpointStore : DanmakuSegmentCheckpointStore {
        val cleared = mutableListOf<UUID>()
        override fun load(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int): List<CollectedDanmaku>? = null
        override fun save(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int, items: List<CollectedDanmaku>) = true
        override fun clear(workId: UUID) { cleared += workId }
        override fun cancel(workId: UUID) { cleared += workId }
    }

    private class RecordingNativeCheckpointStore : NativeCollectionCheckpointStore {
        val cleared = mutableListOf<UUID>()
        override fun load(workId: UUID, fingerprint: String): NativeCollectionCheckpoint? = null
        override fun save(workId: UUID, checkpoint: NativeCollectionCheckpoint) = Unit
        override fun clear(workId: UUID) { cleared += workId }
    }
}
