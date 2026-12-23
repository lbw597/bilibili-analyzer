package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.CommentQuote
import com.lbw597.bilibilianalyzer.DanmakuPeak
import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.MobileVideo
import com.lbw597.bilibilianalyzer.ReportSummary
import com.lbw597.bilibilianalyzer.SentimentSummary
import com.lbw597.bilibilianalyzer.VideoMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ReportHistorySummaryTest {
    @Test
    fun emptyHistoryReturnsNoRows() {
        assertEquals(emptyList<ReportHistorySummary>(), summarizeReportHistory(emptyList()))
    }

    @Test
    fun compactSnapshotsPreserveTheSameAggregateAsFullReports() {
        val reports = listOf(
            report("snapshot-a", 22, "2026-01-10T00:00:00Z", comments = 4, danmaku = 5,
                positive = 2, neutral = 1, negative = 1, completed = 1, planned = 2, status = "partial"),
            report("snapshot-b", 22, "2026-01-11T00:00:00Z", comments = 3, danmaku = 8,
                positive = 1, neutral = 1, negative = 1, completed = 1, planned = 1, status = "complete"),
        )
        val fromReports = ReportHistorySummarizer.summarize(reports)
        val fromSnapshots = ReportHistorySummarizer.summarizeSnapshots(reports.map(MobileReport::toHistorySnapshot))

        assertEquals(fromReports, fromSnapshots)
        val row = fromSnapshots.single()
        assertEquals("partial", row.collectorStatus)
        assertEquals(2, row.reportCount)
        assertEquals(2L, row.completedVideos)
        assertEquals(3L, row.plannedVideos)
        assertEquals(2L, row.totalVideos)
        assertEquals(7L, row.totalComments)
        assertEquals(13L, row.totalDanmaku)
        assertEquals(3L, row.positive)
        assertEquals(2L, row.neutral)
        assertEquals(2L, row.negative)
        assertEquals("2026-01-11T00:00:00Z", row.latestExportedAt)
    }

    @Test
    fun duplicateReportIdsAreCountedOnceAndNewestDuplicateWins() {
        val old = report("same", 4, "2026-01-01T00:00:00Z", comments = 1, danmaku = 2)
        val newest = report("same", 4, "2026-01-02T00:00:00Z", comments = 9, danmaku = 8)
        val row = ReportHistorySummary.summarize(listOf(old, newest, report("other", 4, "2026-01-03T00:00:00Z", comments = 3, danmaku = 4))).single()

        assertEquals(2, row.reportCount)
        assertEquals(12L, row.totalComments)
        assertEquals(12L, row.totalDanmaku)
        assertEquals("2026-01-03T00:00:00Z", row.latestExportedAt)
    }

    @Test
    fun duplicateIdConflictResolutionIsIndependentOfInputOrder() {
        val first = report("conflict", 12, "2026-01-10T00:00:00Z", comments = 2)
        val second = report("conflict", 13, "2026-01-10T00:00:00Z", comments = 5)

        assertEquals(
            summarizeReportHistory(listOf(first, second)),
            summarizeReportHistory(listOf(second, first)),
        )
    }

    @Test
    fun duplicateIdsWithEqualTimestampsAndDifferentSentimentRemainDeterministic() {
        val first = report("sentiment-conflict", 23, "2026-01-10T00:00:00Z", comments = 2,
            positive = 2, neutral = 0, negative = 0)
        val second = report("sentiment-conflict", 23, "2026-01-10T00:00:00Z", comments = 2,
            positive = 0, neutral = 0, negative = 2)
        val forward = ReportHistorySummarizer.summarizeSnapshots(listOf(first, second).map(MobileReport::toHistorySnapshot))
        val reverse = ReportHistorySummarizer.summarizeSnapshots(listOf(second, first).map(MobileReport::toHistorySnapshot))

        assertEquals(forward, reverse)
        assertEquals(1, forward.single().reportCount)
        assertEquals(2L, forward.single().positive + forward.single().neutral + forward.single().negative)
    }

    @Test
    fun partialAndUnknownRowsNeverClaimCompleteAndUnknownCountsStayNull() {
        val partial = report("partial", 5, "2026-02-01T00:00:00Z", status = "partial", completed = 1, planned = 2)
        val unknown = report("unknown", 6, "2026-02-02T00:00:00Z", status = "unknown", completed = null, planned = null)
        val rows = ReportHistorySummarizer.summarize(listOf(partial, unknown))

        assertEquals("series:6", rows[0].groupKey)
        assertEquals("unknown", rows[0].collectorStatus)
        assertNull(rows[0].completedVideos)
        assertNull(rows[0].plannedVideos)
        assertFalse(rows[0].isComplete)
        assertEquals("partial", rows[1].collectorStatus)
        assertEquals(1L, rows[1].completedVideos)
        assertEquals(2L, rows[1].plannedVideos)
        assertFalse(rows[1].isComplete)
    }

    @Test
    fun unknownStatusPropagatesAcrossReportsInOneSeriesEvenWhenCountsAreKnown() {
        val complete = report("complete", 10, "2026-02-03T00:00:00Z", completed = 2, planned = 2)
        val unknown = report("unknown-same-series", 10, "2026-02-04T00:00:00Z",
            status = "unknown", completed = 1, planned = 3)

        val row = summarizeReportHistory(listOf(complete, unknown)).single()

        assertEquals("unknown", row.collectorStatus)
        assertEquals(3L, row.completedVideos)
        assertEquals(5L, row.plannedVideos)
        assertFalse(row.isComplete)
    }

    @Test
    fun incompleteRunMakesTheWholeSeriesPartialEvenIfAnotherReportIsComplete() {
        val complete = report("complete-in-series", 11, "2026-02-03T00:00:00Z", completed = 2, planned = 2)
        val partial = report("partial-in-series", 11, "2026-02-04T00:00:00Z",
            status = "partial", completed = 1, planned = 4)

        val row = summarizeReportHistory(listOf(complete, partial)).single()

        assertEquals("partial", row.collectorStatus)
        assertEquals(3L, row.completedVideos)
        assertEquals(6L, row.plannedVideos)
        assertFalse(row.isComplete)
    }

    @Test
    fun completeLabelWithUnknownCompletionCountsIsDowngradedToUnknown() {
        val inconsistent = report("unverified-complete", 14, "2026-02-05T00:00:00Z",
            status = "complete", completed = null, planned = null)

        val row = summarizeReportHistory(listOf(inconsistent)).single()

        assertEquals("unknown", row.collectorStatus)
        assertNull(row.completedVideos)
        assertNull(row.plannedVideos)
        assertFalse(row.isComplete)
    }

    @Test
    fun completeLabelWithMismatchedVideoTotalIsDowngradedToUnknown() {
        val inconsistent = report("under-counted", 15, "2026-02-06T00:00:00Z",
            status = "complete", completed = 2, planned = 2)

        val row = summarizeReportHistory(listOf(inconsistent)).single()

        assertEquals("unknown", row.collectorStatus)
        assertEquals(1L, row.totalVideos)
        assertFalse(row.isComplete)
    }

    @Test
    fun aggregatesReportsBySeriesAndSumsSentimentCounts() {
        val first = report("first", 7, "2026-03-01T00:00:00+08:00", comments = 3, danmaku = 5,
            positive = 1, neutral = 1, negative = 1, completed = 1, planned = 1, seriesName = "第七期")
        val second = report("second", 7, "2026-03-02T00:00:00+08:00", comments = 2, danmaku = 4,
            positive = 0, neutral = 1, negative = 1, completed = 1, planned = 1, seriesName = "第七期")
        val row = summarizeReportHistory(listOf(second, first)).single()

        assertEquals("series:7", row.periodKey)
        assertEquals("第七期", row.seriesName)
        assertEquals(2, row.reportCount)
        assertEquals("complete", row.status)
        assertEquals(2L, row.completedVideos)
        assertEquals(2L, row.plannedVideos)
        assertEquals(2L, row.totalVideos)
        assertEquals(5L, row.totalComments)
        assertEquals(9L, row.totalDanmaku)
        assertEquals(1L, row.positive)
        assertEquals(2L, row.neutral)
        assertEquals(2L, row.negative)
        assertTrue(row.isComplete)
    }

    @Test
    fun preservesOffsetStringAndSortsByInstantNewestFirst() {
        val older = report("older", 8, "2026-04-01T00:00:00+08:00")
        val newer = report("newer", 9, "2026-03-31T17:00:00Z")
        val rows = summarizeReportHistory(listOf(older, newer))

        assertEquals(listOf("series:9", "series:8"), rows.map { it.groupKey })
        assertEquals("2026-03-31T17:00:00Z", rows.first().latestExportedAt)
        assertEquals("2026-04-01T00:00:00+08:00", rows.last().latestExportedAt)
    }

    @Test
    fun reportsWithoutSeriesUseReportIdFallbackGroups() {
        val left = report("offline-a", null, "2026-05-01T00:00:00Z", seriesName = "")
        val right = report("offline-b", null, "2026-05-02T00:00:00Z", seriesName = "")
        val rows = summarizeReportHistory(listOf(left, right))

        assertEquals(listOf("report:offline-b", "report:offline-a"), rows.map { it.groupKey })
        assertEquals(listOf(null, null), rows.map { it.seriesNumber })
    }

    @Test
    fun reportsWithoutNumberUseReportIdEvenWhenSeriesNameIsPresent() {
        val first = report("named-a", null, "2026-05-03T00:00:00Z", seriesName = " 未编号期 ")
        val second = report("named-b", null, "2026-05-04T00:00:00Z", seriesName = "未编号期")

        val rows = summarizeReportHistory(listOf(first, second))

        assertEquals(listOf("report:named-b", "report:named-a"), rows.map { it.groupKey })
        assertEquals(listOf(1, 1), rows.map { it.reportCount })
    }

    @Test
    fun countOverflowFailsInsteadOfWrappingToANegativeTotal() {
        val first = report("large-1", 13, "2026-06-01T00:00:00Z").copy(
            summary = ReportSummary(Long.MAX_VALUE, 0, 0, 0, 0),
        )
        val second = report("large-2", 13, "2026-06-02T00:00:00Z").copy(
            summary = ReportSummary(1, 0, 0, 0, 0),
        )

        assertThrows(ArithmeticException::class.java) {
            summarizeReportHistory(listOf(first, second))
        }
    }

    private fun report(
        id: String,
        seriesNumber: Long?,
        exportedAt: String,
        comments: Long = 0,
        danmaku: Long = 0,
        status: String = "complete",
        completed: Long? = 1,
        planned: Long? = 1,
        positive: Long = 0,
        neutral: Long = comments,
        negative: Long = 0,
        seriesName: String = "期 " + seriesNumber,
    ): MobileReport {
        val video = MobileVideo(
            aid = id.filter(Char::isDigit).ifEmpty { "1" }, bvid = null, title = id, ownerName = "UP",
            bilibiliUrl = null, durationSeconds = null, collectionStrategy = "time", collectionCompleteness = "complete",
            reportedTotal = null,
            metrics = VideoMetrics(views = 0, comments = comments, subReplies = 0, danmaku = danmaku, danmakuDensityPerMinute = 0.0),
            sentiment = SentimentSummary("dictionary", null, null, "comment_only", positive, neutral, negative,
                classified = comments, abstained = 0, unprocessed = 0, total = comments,
                coverage = if (comments == 0L) 0.0 else 1.0),
            topComments = emptyList<CommentQuote>(), peaks = emptyList<DanmakuPeak>(),
        )
        return MobileReport(id, exportedAt, seriesNumber = seriesNumber, seriesName = seriesName,
            collectorStatus = status, completedVideos = completed, plannedVideos = planned,
            summary = ReportSummary(1, comments, 0, danmaku, 0), videos = listOf(video))
    }
}
