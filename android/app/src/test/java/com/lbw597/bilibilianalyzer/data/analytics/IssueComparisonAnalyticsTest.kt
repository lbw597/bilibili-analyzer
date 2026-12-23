package com.lbw597.bilibilianalyzer.data.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IssueComparisonAnalyticsTest {
    @Test
    fun emptyOrSingleNumberedIssueHasNoComparison() {
        assertEquals(emptyList<IssueComparison>(), IssueComparisonAnalytics.compare(emptyList()))
        assertEquals(emptyList<IssueComparison>(), IssueComparisonAnalytics.compare(listOf(summary(5))))
        assertEquals(emptyList<IssueComparison>(), IssueComparisonAnalytics.compare(listOf(summary(null), summary(null, reportId = "other"))))
    }

    @Test
    fun comparisonsAreOrderedByIssueAndUsePerVideoAverages() {
        val input = listOf(
            summary(8, videos = 4, comments = 40, danmaku = 80, positive = 5, neutral = 3, negative = 2),
            summary(3, videos = 2, comments = 20, danmaku = 10, positive = 2, neutral = 3, negative = 5),
            summary(12, videos = 1, comments = 4, danmaku = 30, positive = 0, neutral = 0, negative = 0),
        )

        val comparisons = IssueComparisonAnalytics.compare(input)

        assertEquals(listOf(3L, 8L), comparisons.map { it.previous.seriesNumber })
        assertEquals(listOf(8L, 12L), comparisons.map { it.current.seriesNumber })
        assertEquals(10.0, comparisons[0].previous.averageCommentsPerVideo!!, 0.001)
        assertEquals(10.0, comparisons[0].current.averageCommentsPerVideo!!, 0.001)
        assertEquals(0.0, comparisons[0].averageCommentsChange!!, 0.001)
        assertEquals(5.0, comparisons[0].previous.averageDanmakuPerVideo!!, 0.001)
        assertEquals(20.0, comparisons[0].current.averageDanmakuPerVideo!!, 0.001)
        assertEquals(15.0, comparisons[0].averageDanmakuChange!!, 0.001)
        assertEquals(0.5, comparisons[0].previous.negativeRate!!, 0.001)
        assertEquals(0.2, comparisons[0].current.negativeRate!!, 0.001)
        assertEquals(-30.0, comparisons[0].negativeRateChangePercentagePoints!!, 0.001)
    }

    @Test
    fun partialRunsRemainComparableAndExposeTheirStatuses() {
        val previous = summary(20, videos = 2, comments = 7, danmaku = 4, status = "partial", reportCount = 2)
        val current = summary(21, videos = 3, comments = 12, danmaku = 9, status = "complete")

        val comparison = IssueComparisonAnalytics.compare(listOf(current, previous)).single()

        assertEquals("partial", comparison.previous.collectorStatus)
        assertEquals("complete", comparison.current.collectorStatus)
        assertEquals(2, comparison.previous.reportCount)
        assertEquals(3.5, comparison.previous.averageCommentsPerVideo!!, 0.001)
        assertEquals(4.0, comparison.current.averageCommentsPerVideo!!, 0.001)
    }

    @Test
    fun unknownStatusAndNoClassifiedCommentsHaveNoNegativeRate() {
        val previous = summary(30, positive = 2, neutral = 3, negative = 5, status = "unknown")
        val current = summary(31, positive = 0, neutral = 0, negative = 0, status = "partial")

        val comparison = IssueComparisonAnalytics.compare(listOf(previous, current)).single()

        assertNull(comparison.previous.classifiedComments)
        assertNull(comparison.previous.negativeRate)
        assertEquals(0L, comparison.current.classifiedComments)
        assertNull(comparison.current.negativeRate)
        assertNull(comparison.negativeRateChangePercentagePoints)
    }

    @Test
    fun zeroVideoPeriodHasNoPerVideoAverage() {
        val comparison = IssueComparisonAnalytics.compare(listOf(
            summary(40, videos = 0, comments = 12, danmaku = 6),
            summary(41, videos = 2, comments = 10, danmaku = 20),
        )).single()

        assertNull(comparison.previous.averageCommentsPerVideo)
        assertNull(comparison.previous.averageDanmakuPerVideo)
        assertNull(comparison.averageCommentsChange)
        assertNull(comparison.averageDanmakuChange)
    }

    @Test
    fun duplicateIssueRowsChooseTheNewestSummaryDeterministically() {
        val older = summary(50, comments = 10, exportedAt = "2026-12-20T00:00:00Z")
        val newer = summary(50, comments = 30, exportedAt = "2026-12-21T00:00:00Z")
        val next = summary(51, comments = 60)
        val forward = IssueComparisonAnalytics.compare(listOf(older, newer, next))
        val reverse = IssueComparisonAnalytics.compare(listOf(next, newer, older))

        assertEquals(forward, reverse)
        assertEquals(30.0, forward.single().previous.averageCommentsPerVideo!!, 0.001)
    }

    private fun summary(
        seriesNumber: Long?,
        videos: Long = 1,
        comments: Long = 10,
        danmaku: Long = 20,
        positive: Long = 4,
        neutral: Long = 4,
        negative: Long = 2,
        status: String = "complete",
        reportCount: Int = 1,
        reportId: String = "report-" + seriesNumber,
        exportedAt: String = "2026-12-22T00:00:00Z",
    ) = ReportHistorySummary(
        groupKey = seriesNumber?.let { "series:" + it } ?: "report:" + reportId,
        seriesNumber = seriesNumber,
        seriesName = seriesNumber?.let { "第" + it + "期" }.orEmpty(),
        reportCount = reportCount,
        collectorStatus = status,
        completedVideos = videos.takeIf { status == "complete" },
        plannedVideos = videos.takeIf { status == "complete" },
        totalVideos = videos,
        totalComments = comments,
        totalDanmaku = danmaku,
        positive = positive,
        neutral = neutral,
        negative = negative,
        latestExportedAt = exportedAt,
    )
}
