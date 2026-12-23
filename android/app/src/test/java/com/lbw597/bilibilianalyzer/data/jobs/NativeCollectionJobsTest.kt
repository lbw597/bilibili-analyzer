package com.lbw597.bilibilianalyzer.data.jobs

import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.data.analytics.CollectedVideoAnalysis
import com.lbw597.bilibilianalyzer.data.analytics.VideoAnalyzer
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionResult
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionStrategy
import com.lbw597.bilibilianalyzer.data.collector.CollectionCompleteness
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class NativeCollectionJobsTest {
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
    fun progressNeverExposesSecretOrCommentText() = runBlocking {
        val progress = mutableListOf<NativeCollectionProgress>()
        NativeCollectionRunner(FakeBackend()) { "progress-key" }
            .run(NativeCollectionRequest(389, 1, NativeCommentStrategy.TIME)) { progress += it }
        assertTrue(progress.isNotEmpty())
        assertTrue(progress.all { it.stageCode in setOf("video", "comments") })
        assertTrue(progress.all { it.completedVideos in 0..it.plannedVideos })
    }

    private class FakeBackend(private val failAid: Long? = null, private val cancelAid: Long? = null) : NativeCollectionBackend {
        var seriesCalls = 0
        val directRequests = mutableListOf<Long>()
        val collected = mutableListOf<Long>()
        override suspend fun latestSeries(): WeeklySeries? { seriesCalls++; return WeeklySeries(389, "合成期", "") }
        override suspend fun seriesInfo(number: Long): WeeklySeries? { seriesCalls++; return WeeklySeries(number, "合成期", "") }
        override suspend fun listVideos(number: Long): List<WeeklyVideo> = listOf(video(1), video(2), video(3))
        override suspend fun videoByAid(aid: Long): WeeklyVideo { directRequests += aid; return video(aid) }
        override suspend fun collectVideo(video: WeeklyVideo, strategy: NativeCommentStrategy, onStage: suspend (String) -> Unit): CollectedVideoAnalysis {
            collected += video.aid
            if (video.aid == failAid) throw IOException("unexposed transport failure")
            if (video.aid == cancelAid) throw CancellationException("unexposed cancellation")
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
}
