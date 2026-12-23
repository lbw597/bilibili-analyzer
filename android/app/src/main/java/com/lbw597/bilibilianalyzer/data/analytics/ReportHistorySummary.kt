package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.ReportSummary
import java.time.Instant
import java.time.OffsetDateTime

/** One deterministic, read-only aggregate row for reports belonging to one weekly series. */
data class ReportHistorySummary(
    /** A series:number key for a series report, or a report:id key without a series number. */
    val groupKey: String,
    val seriesNumber: Long?,
    val seriesName: String,
    val reportCount: Int,
    /** complete, partial, or unknown; unknown never claims a complete run. */
    val collectorStatus: String,
    /** Both values are null when at least one report does not provide the pair. */
    val completedVideos: Long?,
    val plannedVideos: Long?,
    val totalVideos: Long,
    val totalComments: Long,
    val totalDanmaku: Long,
    val positive: Long,
    val neutral: Long,
    val negative: Long,
    /** The original exported_at string from the newest report; its offset is preserved. */
    val latestExportedAt: String,
) {
    val periodKey: String get() = groupKey
    val status: String get() = collectorStatus
    val isComplete: Boolean get() = collectorStatus == STATUS_COMPLETE

    companion object {
        fun summarize(reports: List<MobileReport>): List<ReportHistorySummary> =
            ReportHistorySummarizer.summarize(reports)

        fun aggregate(reports: List<MobileReport>): List<ReportHistorySummary> = summarize(reports)
    }
}

/** Bounded metadata copied from one stored report so the UI need not retain many full report payloads. */
data class ReportHistorySnapshot(
    val reportId: String,
    val exportedAt: String,
    val sourceRunId: String,
    val seriesNumber: Long?,
    val seriesName: String,
    val collectorStatus: String,
    val completedVideos: Long?,
    val plannedVideos: Long?,
    val summary: ReportSummary,
    val positive: Long,
    val neutral: Long,
    val negative: Long,
)

fun MobileReport.toHistorySnapshot(): ReportHistorySnapshot = ReportHistorySnapshot(
    reportId = reportId,
    exportedAt = exportedAt,
    sourceRunId = sourceRunId,
    seriesNumber = seriesNumber,
    seriesName = seriesName,
    collectorStatus = collectorStatus,
    completedVideos = completedVideos,
    plannedVideos = plannedVideos,
    summary = summary,
    positive = videos.fold(0L) { total, video -> Math.addExact(total, video.sentiment.positive) },
    neutral = videos.fold(0L) { total, video -> Math.addExact(total, video.sentiment.neutral) },
    negative = videos.fold(0L) { total, video -> Math.addExact(total, video.sentiment.negative) },
)

/** Groups reports after de-duplicating report_id and sorts periods newest-first. */
object ReportHistorySummarizer {
    private const val STATUS_COMPLETE = "complete"
    private const val STATUS_PARTIAL = "partial"
    private const val STATUS_UNKNOWN = "unknown"

    fun summarize(reports: List<MobileReport>): List<ReportHistorySummary> {
        return summarizeSnapshots(reports.map(MobileReport::toHistorySnapshot))
    }

    fun summarizeSnapshots(reports: List<ReportHistorySnapshot>): List<ReportHistorySummary> {
        if (reports.isEmpty()) return emptyList()

        val unique = reports.groupBy { it.reportId }.values.map { candidates ->
            candidates.maxWithOrNull(reportNewestComparator)!!
        }
        return unique.groupBy(::groupKey)
            .values
            .map(::aggregateGroup)
            .sortedWith(compareByDescending<AggregatedGroup> { it.latestInstant != null }
                .thenByDescending { it.latestInstant }
                .thenByDescending { it.latestExportedAt }
                .thenBy { it.summary.groupKey })
            .map { it.summary }
    }

    private fun aggregateGroup(reports: List<ReportHistorySnapshot>): AggregatedGroup {
        val newest = reports.maxWithOrNull(reportNewestComparator)!!
        val knownCounts = reports.all { it.completedVideos != null && it.plannedVideos != null }
        val completed = if (knownCounts) checkedSum(reports.map { it.completedVideos!! }) else null
        val planned = if (knownCounts) checkedSum(reports.map { it.plannedVideos!! }) else null
        val totalVideos = checkedSum(reports.map { it.summary.videos })
        val status = aggregateStatus(reports, completed, planned, totalVideos)
        val summary = ReportHistorySummary(
            groupKey = groupKey(newest),
            seriesNumber = newest.seriesNumber,
            seriesName = newest.seriesName,
            reportCount = reports.size,
            collectorStatus = status,
            completedVideos = completed,
            plannedVideos = planned,
            totalVideos = totalVideos,
            totalComments = checkedSum(reports.map { it.summary.comments }),
            totalDanmaku = checkedSum(reports.map { it.summary.danmaku }),
            positive = checkedSum(reports.map { it.positive }),
            neutral = checkedSum(reports.map { it.neutral }),
            negative = checkedSum(reports.map { it.negative }),
            latestExportedAt = newest.exportedAt,
        )
        return AggregatedGroup(summary, parseInstant(newest.exportedAt))
    }

    private fun aggregateStatus(
        reports: List<ReportHistorySnapshot>,
        completed: Long?,
        planned: Long?,
        totalVideos: Long,
    ): String {
        val statuses = reports.map { it.collectorStatus.lowercase() }
        if (statuses.any { it !in setOf(STATUS_COMPLETE, STATUS_PARTIAL, STATUS_UNKNOWN) }) {
            return STATUS_UNKNOWN
        }
        if (statuses.any { it == STATUS_UNKNOWN }) return STATUS_UNKNOWN
        if (statuses.all { it == STATUS_COMPLETE }) {
            return if (completed != null && planned != null && completed == planned && completed == totalVideos) {
                STATUS_COMPLETE
            } else STATUS_UNKNOWN
        }
        return STATUS_PARTIAL
    }

    private fun groupKey(report: ReportHistorySnapshot): String =
        report.seriesNumber?.let { "series:" + it }
            ?: report.seriesName.trim().takeIf { it.isNotEmpty() }?.let { "series-name:" + it }
            ?: ("report:" + report.reportId)

    private data class AggregatedGroup(
        val summary: ReportHistorySummary,
        val latestInstant: Instant?,
        val latestExportedAt: String = summary.latestExportedAt,
    )

    private fun parseInstant(raw: String): Instant? =
        runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()

    private fun checkedSum(values: Iterable<Long>): Long =
        values.fold(0L) { sum, value -> Math.addExact(sum, value) }

    private val reportNewestComparator = Comparator<ReportHistorySnapshot> { left, right ->
        val leftInstant = parseInstant(left.exportedAt)
        val rightInstant = parseInstant(right.exportedAt)
        when {
            leftInstant != null && rightInstant != null -> {
                val byInstant = leftInstant.compareTo(rightInstant)
                if (byInstant != 0) byInstant else left.exportedAt.compareTo(right.exportedAt)
            }
            leftInstant != null -> 1
            rightInstant != null -> -1
            else -> left.exportedAt.compareTo(right.exportedAt)
        }.let { byTime ->
            if (byTime != 0) byTime else canonicalTieKey(left).compareTo(canonicalTieKey(right))
        }
    }

    private fun canonicalTieKey(report: ReportHistorySnapshot): String = buildString {
        append(report.sourceRunId).append('|')
        append(report.seriesNumber ?: Long.MIN_VALUE).append('|')
        append(report.seriesName).append('|')
        append(report.collectorStatus).append('|')
        append(report.completedVideos ?: Long.MIN_VALUE).append('|')
        append(report.plannedVideos ?: Long.MIN_VALUE).append('|')
        append(report.summary.videos).append('|')
        append(report.summary.comments).append('|')
        append(report.summary.danmaku).append('|')
        append(report.summary.subReplies).append('|').append(report.summary.views)
        append('|').append(report.positive).append(',')
        append(report.neutral).append(',')
        append(report.negative)
    }
}

fun summarizeReportHistory(reports: List<MobileReport>): List<ReportHistorySummary> =
    ReportHistorySummarizer.summarize(reports)

private const val STATUS_COMPLETE = "complete"
