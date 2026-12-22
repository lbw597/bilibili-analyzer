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
        override suspend fun latestSeries(): WeeklySeries? { seriesCalls++; return WeeklySeries(389, "合成期", "") }
        override suspend fun seriesInfo(number: Long): WeeklySeries? { seriesCalls++; return WeeklySeries(number, "合成期", "") }
        override suspend fun listVideos(number: Long): List<WeeklyVideo> = listOf(video(1), video(2), video(3))
        override suspend fun videoByAid(aid: Long): WeeklyVideo { directRequests += aid; return video(aid) }
        override suspend fun collectVideo(video: WeeklyVideo, strategy: NativeCommentStrategy, onStage: suspend (String) -> Unit): CollectedVideoAnalysis {
            if (video.aid == failAid) throw IOException("unexposed transport failure")
            if (video.aid == cancelAid) throw CancellationException("unexposed cancellation")
            onStage("comments")
            return CollectedVideoAnalysis(video, VideoAnalyzer.analyze(emptyList(), emptyList(), 120),
                CommentCollectionResult(emptyList(), 0, CommentCollectionStrategy.TIME, CollectionCompleteness.COMPLETE, emptyList()))
        }

        private fun video(aid: Long) = WeeklyVideo(aid, "BV1" + aid, aid, "合成视频", "合成UP主", 9,
            100, 0, 0, 0, 0, 0, 0, 120, "", 0)
    }
}
