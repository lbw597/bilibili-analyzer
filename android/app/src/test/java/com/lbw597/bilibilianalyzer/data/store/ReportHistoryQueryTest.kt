package com.lbw597.bilibilianalyzer.data.store

import com.lbw597.bilibilianalyzer.ReportSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportHistoryQueryTest {
    @Test
    fun emptyInputReturnsEmptyList() {
        assertEquals(emptyList<StoredMobileReport>(), queryReportHistory(emptyList()))
    }

    @Test
    fun blankAndWhitespaceSearchReturnAllNewestFirst() {
        val rows = listOf(
            report("key-b", "report-b", "Alpha", "partial", "2026-01-01T10:00:00Z"),
            report("key-a", "report-a", "Beta", "complete", "2026-01-02T10:00:00Z"),
        )

        assertEquals(listOf("key-a", "key-b"), queryReportHistory(rows).map { it.storageKey })
        assertEquals(
            listOf("key-a", "key-b"),
            queryReportHistory(rows, ReportHistoryQuery(searchText = "  \t ")).map { it.storageKey },
        )
    }

    @Test
    fun searchesReportIdSeriesNameAndStatusCaseInsensitivelyAfterTrimming() {
        val rows = listOf(
            report("key-a", "North-Report", "阿尔法系列", "partial", "2026-01-01T00:00:00Z"),
            report("key-b", "south-report", "Beta Series", "complete", "2026-01-02T00:00:00Z"),
            report("key-c", "west-report", "Gamma Series", "unknown", "2026-01-03T00:00:00Z"),
        )

        assertEquals(listOf("key-a"), queryReportHistory(rows, ReportHistoryQuery("  NORTH ")).map { it.storageKey })
        assertEquals(listOf("key-b"), queryReportHistory(rows, ReportHistoryQuery(" beta series ")).map { it.storageKey })
        assertEquals(listOf("key-c"), queryReportHistory(rows, ReportHistoryQuery(" UNKNOWN ")).map { it.storageKey })
    }

    @Test
    fun comparesOffsetsByInstantAndBreaksTimestampTiesByStorageKey() {
        val rows = listOf(
            report("key-c", "r-c", "same", "complete", "2026-01-02T10:00:00+02:00"),
            report("key-b", "r-b", "same", "complete", "2026-01-02T08:00:00Z"),
            report("key-a", "r-a", "same", "complete", "2026-01-02T09:00:00Z"),
        )

        assertEquals(listOf("key-a", "key-b", "key-c"), queryReportHistory(rows).map { it.storageKey })
        assertEquals(
            listOf("key-b", "key-c", "key-a"),
            queryReportHistory(rows, ReportHistoryQuery(sortOrder = ReportHistorySortOrder.OLDEST_FIRST))
                .map { it.storageKey },
        )
    }

    @Test
    fun malformedTimestampsSortLastInBothDirectionsAndTieByStorageKey() {
        val rows = listOf(
            report("invalid-z", "r-z", "z", "partial", "not-a-timestamp"),
            report("old", "r-old", "old", "partial", "2026-01-01T00:00:00Z"),
            report("invalid-a", "r-a", "a", "partial", ""),
            report("new", "r-new", "new", "partial", "2026-01-02T00:00:00Z"),
        )

        assertEquals(listOf("new", "old", "invalid-a", "invalid-z"), queryReportHistory(rows).map { it.storageKey })
        assertEquals(
            listOf("old", "new", "invalid-a", "invalid-z"),
            queryReportHistory(rows, ReportHistoryQuery(sortOrder = ReportHistorySortOrder.OLDEST_FIRST))
                .map { it.storageKey },
        )
    }

    private fun report(
        key: String,
        reportId: String,
        seriesName: String,
        status: String,
        exportedAt: String,
    ) = StoredMobileReport(
        storageKey = key,
        reportId = reportId,
        contentHash = "0".repeat(64),
        exportedAt = exportedAt,
        seriesNumber = null,
        seriesName = seriesName,
        collectorStatus = status,
        sizeBytes = 0,
        summary = ReportSummary(videos = 0, comments = 0, subReplies = 0, danmaku = 0, views = 0),
    )
}
