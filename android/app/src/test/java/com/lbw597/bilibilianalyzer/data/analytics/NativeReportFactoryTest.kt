package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.MobileReportDecoder
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionResult
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionStrategy
import com.lbw597.bilibilianalyzer.data.collector.CollectionCompleteness
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Assert.assertThrows

class NativeReportFactoryTest {
    @Test
    fun createsV1ReportAndEncoderRoundTripsCollectionMetrics() {
        val video = WeeklyVideo(
            aid = 123,
            bvid = "BV1abc",
            cid = 88,
            title = "合成视频",
            ownerName = "合成UP",
            ownerMid = 77,
            views = 100,
            danmaku = 0,
            replies = 2,
            favorites = 1,
            coins = 1,
            shares = 0,
            likes = 5,
            durationSeconds = 120,
            coverUrl = "",
            publishedAtEpochSeconds = 0,
        )
        val analysis = VideoAnalyzer.analyze(
            listOf(AnalysisComment(1, 2, "真好看", 5, 2, upReplied = true)),
            List(5) { AnalysisDanmaku(30_000, 1, 0xFFFFFF, 0, "真棒") },
            durationSeconds = 120,
            ownerMid = 77,
        )
        val collection = CommentCollectionResult(
            comments = emptyList(),
            reportedTotal = 10,
            strategy = CommentCollectionStrategy.TIME,
            completeness = CollectionCompleteness.PARTIAL,
            modeStats = emptyList(),
        )
        val report = NativeReportFactory.build(
            WeeklySeries(10, "合成期", ""),
            listOf(CollectedVideoAnalysis(video, analysis, collection)),
            plannedVideos = 1,
            completedVideos = 1,
            runId = "synthetic-run",
            reportId = "synthetic-report-native",
        )

        val decoded = MobileReportDecoder.decode(com.lbw597.bilibilianalyzer.MobileReportEncoder.encode(report))
        assertEquals("complete", decoded.collectorStatus)
        assertEquals("time", decoded.videos.single().collectionStrategy)
        assertEquals("partial", decoded.videos.single().collectionCompleteness)
        assertEquals("https://www.bilibili.com/video/BV1abc", decoded.videos.single().bilibiliUrl)
        assertEquals("https://www.bilibili.com/video/BV1abc?t=30", decoded.videos.single().peaks.firstOrNull()?.bilibiliUrl)
        assertEquals(1L, decoded.summary.comments)
        assertEquals(5L, decoded.summary.danmaku)
    }

    @Test
    fun missingSeriesAndFailedVideoDoNotClaimCompleteRun() {
        val report = NativeReportFactory.build(null, emptyList(), plannedVideos = 2, completedVideos = 0)
        assertEquals("partial", report.collectorStatus)
        assertNull(report.seriesNumber)
        assertEquals(0L, report.completedVideos)
        assertEquals(2L, report.plannedVideos)
        assertEquals(0L, report.summary.videos)
    }

    @Test
    fun completeRunRequiresMatchingVideoAnalyses() {
        assertThrows(IllegalArgumentException::class.java) {
            NativeReportFactory.build(null, emptyList(), plannedVideos = 2, completedVideos = 2)
        }
    }

    @Test
    fun partialRunRequiresMatchingVideoAnalyses() {
        assertThrows(IllegalArgumentException::class.java) {
            NativeReportFactory.build(null, emptyList(), plannedVideos = 2, completedVideos = 1)
        }
    }
}
