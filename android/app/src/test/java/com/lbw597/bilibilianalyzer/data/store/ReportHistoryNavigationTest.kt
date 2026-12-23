package com.lbw597.bilibilianalyzer.data.store

import com.lbw597.bilibilianalyzer.ReportSummary
import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportHistoryNavigationTest {
    @Test
    fun emptyHistoryDoesNotLoadSnapshots() {
        val navigation = buildReportHistoryNavigation(emptyList()) {
            error("Empty history must not invoke the loader")
        }

        assertTrue(navigation.summaries.isEmpty())
        assertTrue(navigation.storageKeysByGroup.isEmpty())
    }

    @Test
    fun unreadableNewestNeverBecomesTheSummaryTarget() {
        val older = row("readable-old", "2026-12-20T00:00:00Z")
        val newest = row("broken-new", "2026-12-21T00:00:00Z")
        val loaded = mutableListOf<String>()
        val navigation = buildReportHistoryNavigation(listOf(newest, older)) { report ->
            loaded += report.storageKey
            if (report.storageKey == newest.storageKey) null else snapshot(report)
        }

        assertEquals(listOf("broken-new", "readable-old"), loaded)
        assertEquals(1, navigation.summaries.single().reportCount)
        assertEquals(older.exportedAt, navigation.summaries.single().latestExportedAt)
        assertEquals(mapOf("series:10" to older.storageKey), navigation.storageKeysByGroup)
    }

    @Test
    fun entirelyUnreadableHistoryHasNoSummaryTargets() {
        val navigation = buildReportHistoryNavigation(listOf(row("broken", "2026-12-21T00:00:00Z"))) { null }

        assertTrue(navigation.summaries.isEmpty())
        assertTrue(navigation.storageKeysByGroup.isEmpty())
    }

    @Test
    fun targetsFollowTheSummaryInstantAcrossOffsetChanges() {
        val earlier = row("earlier", "2026-12-21T00:30:00+01:00")
        val later = row("later", "2026-12-21T00:00:00Z")
        val navigation = buildReportHistoryNavigation(listOf(earlier, later), ::snapshot)

        assertEquals(later.exportedAt, navigation.summaries.single().latestExportedAt)
        assertEquals(later.storageKey, navigation.storageKeysByGroup["series:10"])
    }

    @Test
    fun duplicateReportIdUsesRawTimestampTieBreakBeforeSelectingTarget() {
        val lexicalWinner = row(
            "key-offset-winner",
            "2026-12-21T01:00:00+01:00",
            seriesNumber = 30,
            reportId = "same-report",
        )
        val otherOffset = row(
            "key-zulu",
            "2026-12-21T00:00:00Z",
            seriesNumber = 20,
            reportId = "same-report",
        )
        val forward = buildReportHistoryNavigation(listOf(lexicalWinner, otherOffset), ::snapshot)
        val reverse = buildReportHistoryNavigation(listOf(otherOffset, lexicalWinner), ::snapshot)

        assertEquals(forward, reverse)
        assertEquals("series:30", forward.summaries.single().groupKey)
        assertEquals(lexicalWinner.storageKey, forward.storageKeysByGroup["series:30"])
    }

    @Test
    fun duplicateReportIdUsesCanonicalTieBreakForIdenticalTimestamp() {
        val canonicalWinner = row(
            "key-series-30",
            "2026-12-21T00:00:00Z",
            seriesNumber = 30,
            reportId = "same-report",
        )
        val other = row(
            "key-series-20",
            "2026-12-21T00:00:00Z",
            seriesNumber = 20,
            reportId = "same-report",
        )
        val forward = buildReportHistoryNavigation(listOf(canonicalWinner, other), ::snapshot)
        val reverse = buildReportHistoryNavigation(listOf(other, canonicalWinner), ::snapshot)

        assertEquals(forward, reverse)
        assertEquals("series:30", forward.summaries.single().groupKey)
        assertEquals(canonicalWinner.storageKey, forward.storageKeysByGroup["series:30"])
    }

    @Test
    fun equalTimestampTargetsUseAStableStorageKey() {
        val first = row("key-z", "2026-12-21T00:00:00Z", reportId = "same-report")
        val second = row("key-a", first.exportedAt, reportId = "same-report")
        val forward = buildReportHistoryNavigation(listOf(first, second), ::snapshot)
        val reverse = buildReportHistoryNavigation(listOf(second, first), ::snapshot)

        assertEquals(forward, reverse)
        assertEquals(1, forward.summaries.single().reportCount)
        assertEquals("key-a", forward.storageKeysByGroup["series:10"])
    }

    @Test
    fun groupTargetUsesTheSummarizersFirstWinnerForAnExactTie() {
        val first = row("key-z", "2026-12-21T00:00:00Z", reportId = "report-z")
        val second = row("key-a", first.exportedAt, reportId = "report-a")
        val firstWinner = buildReportHistoryNavigation(listOf(first, second)) {
            snapshot(it).copy(sourceRunId = "same-run")
        }
        val reversedWinner = buildReportHistoryNavigation(listOf(second, first)) {
            snapshot(it).copy(sourceRunId = "same-run")
        }

        assertEquals("key-z", firstWinner.storageKeysByGroup["series:10"])
        assertEquals("key-a", reversedWinner.storageKeysByGroup["series:10"])
    }

    @Test
    fun standaloneReportsWithTheSameNameKeepTheirOwnTargets() {
        val first = row("first", "2026-12-20T00:00:00Z", seriesNumber = null)
        val second = row("second", "2026-12-21T00:00:00Z", seriesNumber = null)
        val navigation = buildReportHistoryNavigation(listOf(first, second), ::snapshot)

        assertEquals(2, navigation.summaries.size)
        assertEquals(mapOf("report:first" to "first", "report:second" to "second"), navigation.storageKeysByGroup)
    }

    @Test
    fun targetsUseLoadedSnapshotMetadataInsteadOfIndexGrouping() {
        val report = row("readable", "2026-12-21T00:00:00Z")
        val navigation = buildReportHistoryNavigation(listOf(report)) {
            snapshot(it).copy(seriesNumber = 20)
        }

        assertEquals("series:20", navigation.summaries.single().groupKey)
        assertEquals(mapOf("series:20" to report.storageKey), navigation.storageKeysByGroup)
    }

    private fun row(
        storageKey: String,
        exportedAt: String,
        seriesNumber: Long? = 10,
        reportId: String = storageKey,
    ): StoredMobileReport = StoredMobileReport(
        storageKey = storageKey,
        reportId = reportId,
        contentHash = "unused",
        exportedAt = exportedAt,
        seriesNumber = seriesNumber,
        seriesName = "同名报告",
        collectorStatus = "complete",
        sizeBytes = 1,
        summary = ReportSummary(videos = 1, comments = 1, subReplies = 0, danmaku = 0, views = 1),
    )

    private fun snapshot(report: StoredMobileReport): ReportHistorySnapshot = ReportHistorySnapshot(
        reportId = report.reportId,
        exportedAt = report.exportedAt,
        sourceRunId = report.reportId,
        seriesNumber = report.seriesNumber,
        seriesName = report.seriesName,
        collectorStatus = report.collectorStatus,
        completedVideos = 1,
        plannedVideos = 1,
        summary = report.summary,
        positive = 0,
        neutral = 1,
        negative = 0,
    )
}
